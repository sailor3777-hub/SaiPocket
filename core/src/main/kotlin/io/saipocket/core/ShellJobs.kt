package io.saipocket.core

import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Shell commands as background jobs (ported from SaiHarness core/shell.py). A command that is not done in time is not
 * killed: it keeps running and is followed with shell_output or stopped with shell_stop.
 *
 * Each command runs in its own session (setsid), so its process id is also its group id and [killGroup] takes
 * everything it started down with it. Without setsid only the shell itself can be killed.
 */
class ShellJobs(
    private val shell: String,
    private val environment: Map<String, String>,
    private val killGroup: (Int) -> Unit,
    private val waitSeconds: Long = 45,
) {
    private val jobs = LinkedHashMap<Int, Job>()
    private var nextId = 1

    inner class Job(val id: Int, val folder: File, private val process: Process, private val ownGroup: Boolean) {
        private val output = StringBuilder()
        private var dropped = false
        private val started = System.nanoTime()
        private var ended = 0L
        private var pid = 0
        private var code: Int? = null
        private var state = "running"
        private val done = CountDownLatch(1)

        init {
            thread(isDaemon = true, name = "shell-read-$id") { read() }
            thread(isDaemon = true, name = "shell-watch-$id") {
                if (!done.await(MAX_LIFETIME_SECONDS, TimeUnit.SECONDS)) stop("killed after $MAX_LIFETIME_SECONDS s")
            }
        }

        val running get() = synchronized(this) { state == "running" }

        private fun read() {
            try {
                InputStreamReader(process.inputStream, Charsets.UTF_8).use { reader ->
                    // the first line is the shell's own process id, see start()
                    val first = StringBuilder()
                    while (true) {
                        val c = reader.read()
                        if (c < 0 || c == '\n'.code) break
                        first.append(c.toChar())
                    }
                    synchronized(this) { pid = first.toString().trim().toIntOrNull() ?: 0 }
                    val buffer = CharArray(8192)
                    while (true) {
                        val n = reader.read(buffer)
                        if (n < 0) break
                        synchronized(this) {
                            val room = MAX_OUTPUT_CHARS - output.length
                            if (n > room) dropped = true
                            output.append(buffer, 0, minOf(n, room))
                        }
                    }
                }
            } catch (_: IOException) {
                // the pipe was closed under us by stop()
            }
            val exit = runCatching { process.waitFor() }.getOrNull()
            synchronized(this) {
                code = exit
                if (state == "running") state = "done"
                ended = System.nanoTime()
            }
            done.countDown()
        }

        fun await(seconds: Long) = done.await(seconds, TimeUnit.SECONDS)

        fun stop(why: String = "stopped"): Boolean {
            val group = synchronized(this) {
                if (state != "running") return false
                state = why
                pid
            }
            if (ownGroup && group > 1) runCatching { killGroup(group) }
            process.destroy()
            if (!done.await(2, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                done.await(2, TimeUnit.SECONDS)
            }
            return true
        }

        fun render(offset: Int): String = synchronized(this) {
            val text = output.toString()
            if (offset > text.length) throw ToolError("offset $offset is past the end of the output (it has ${text.length} characters)")
            val status = when (state) {
                "running" -> "still running, ${(System.nanoTime() - started) / 1_000_000_000} s"
                "done" -> "exit code $code"
                else -> state
            }
            val start = maxOf(0, offset)
            val end = minOf(text.length, start + CHUNK_CHARS)
            val body = text.substring(start, end).ifEmpty { if (state == "running") "(no new output yet)" else "(no output)" }
            val tail = when {
                end < text.length -> "\n[truncated: characters $start-$end of ${text.length}; continue with shell_output run_id=$id, offset=$end]"
                state == "running" -> "\n[still running: follow it with shell_output run_id=$id, offset=$end; stop it with shell_stop run_id=$id]"
                dropped -> "\n[the rest of the output was dropped: over $MAX_OUTPUT_CHARS characters]"
                else -> ""
            }
            "[$status; folder ${folder.path}; run_id=$id]\n$body$tail"
        }
    }

    /** Starts a command, waits for it a while and returns the reply for the model. Stop kills the command. */
    fun run(command: String, folder: File, cancel: Cancellation): String {
        if (command.isBlank()) throw ToolError("empty command")
        if (!folder.isDirectory) throw ToolError("folder not found: ${folder.path}")
        val job = start(command, folder)
        cancel.during({ job.stop() }) { job.await(waitSeconds) }
        return job.render(0)
    }

    fun output(id: Int, offset: Int): String = job(id).render(offset)

    fun stop(id: Int): String {
        val job = job(id)
        return if (job.stop()) "run_id=$id was stopped." else "run_id=$id is not running."
    }

    fun stopAll() = synchronized(jobs) { jobs.values.toList() }.forEach { it.stop() }

    private fun job(id: Int) = synchronized(jobs) { jobs[id] }
        ?: throw ToolError("there is no command with run_id=$id (the last $KEEP are kept)")

    private fun start(command: String, folder: File): Job {
        // The command travels as an argument, so nothing in it needs quoting.
        val script = listOf(shell, "-c", "echo \$\$; eval \"\$1\"", "sh", command)
        val (process, ownGroup) = try {
            spawn(listOf("setsid") + script, folder) to true
        } catch (_: IOException) {
            try {
                spawn(script, folder) to false
            } catch (e: IOException) {
                throw ToolError("the shell could not be started: ${e.message}")
            }
        }
        runCatching { process.outputStream.close() } // no keyboard: a command that asks gets end of input
        return synchronized(jobs) {
            val job = Job(nextId++, folder, process, ownGroup)
            jobs[job.id] = job
            jobs.values.filter { it.id <= job.id - KEEP && !it.running }.forEach { jobs.remove(it.id) }
            job
        }
    }

    private fun spawn(command: List<String>, folder: File): Process =
        ProcessBuilder(command).directory(folder).redirectErrorStream(true).apply { environment().putAll(environment) }.start()

    companion object {
        const val MAX_LIFETIME_SECONDS = 3600L
        const val MAX_OUTPUT_CHARS = 1_000_000
        const val CHUNK_CHARS = 10_500
        const val KEEP = 20
    }
}
