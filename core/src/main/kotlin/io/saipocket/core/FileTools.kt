package io.saipocket.core

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * File tools for the model. Relative paths start in [workspace]; absolute ones work wherever Android lets the app go,
 * except [privateFolders] (the app's own data: chats, the encrypted key), unless they are inside the workspace.
 */
class FileTools(
    workspace: File,
    privateFolders: List<File>,
    private val pdfText: (File) -> String = { throw ToolError("PDF is not supported here") },
) {
    private var lastDocument: Pair<String, String>? = null // path with time and size -> its text: a long one is read in chunks

    private val home = workspace.canonicalFile
    private val closed = privateFolders.map { it.canonicalFile }

    fun resolve(path: String): File {
        val text = path.trim()
        val file = (if (text.startsWith("/") || File(text).isAbsolute) File(text) else File(home, text)).canonicalFile
        if (!file.startsWith(home) && closed.any { file.startsWith(it) }) throw ToolError("this folder is closed: it holds the app's own data")
        return file
    }

    fun list(path: String): String {
        val dir = resolve(path)
        if (!dir.exists()) throw ToolError("folder not found: $path")
        if (dir.isFile) throw ToolError("this is a file, not a folder: $path")
        val entries = dir.listFiles() ?: throw ToolError("Android does not allow reading this folder: ${dir.path}")
        val lines = entries.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
            .map { if (it.isDirectory) it.name + "/" else "${it.name}  (${it.length()} bytes)" }
        val shown = lines.take(MAX_LIST).joinToString("\n").ifEmpty { "(empty folder)" }
        return dir.path + "\n" + shown + if (lines.size > MAX_LIST) "\n[...${lines.size - MAX_LIST} more entries]" else ""
    }

    fun read(path: String, offset: Int): String {
        val file = existing(path)
        val text = if (isDocument(file.name)) document(file) else load(file).text
        if (text.isEmpty()) return "(empty file)"
        if (offset !in text.indices) throw ToolError("offset $offset is past the end of the file (it has ${text.length} characters)")
        val end = minOf(text.length, offset + CHUNK)
        return text.substring(offset, end) +
            if (end < text.length) "\n[truncated: characters $offset-$end of ${text.length}; continue with offset=$end]" else ""
    }

    fun search(pattern: String, path: String, cancel: Cancellation): String {
        val regex = try {
            Regex(pattern, RegexOption.IGNORE_CASE)
        } catch (e: IllegalArgumentException) {
            throw ToolError("bad regular expression: ${e.message}")
        }
        val root = resolve(path)
        if (!root.exists()) throw ToolError("not found: $path")
        val found = ArrayList<String>()
        val walk = root.walkTopDown().onEnter { dir ->
            !cancel.isCancelled && dir.name !in IGNORED && (dir.startsWith(home) || closed.none { dir.startsWith(it) })
        }
        for (file in walk) {
            if (cancel.isCancelled || found.size >= MAX_MATCHES) break
            if (!file.isFile || file.length() > MAX_BYTES || isDocument(file.name)) continue
            val text = try { load(file).text } catch (_: ToolError) { continue }
            for ((i, line) in text.lineSequence().withIndex()) {
                if (regex.containsMatchIn(line)) found += "${file.path}:${i + 1}: ${line.trim().take(200)}"
                if (found.size >= MAX_MATCHES) break
            }
        }
        return found.joinToString("\n").ifEmpty { "no matches" } + if (found.size >= MAX_MATCHES) "\n[only the first $MAX_MATCHES matches]" else ""
    }

    fun write(path: String, content: String, overwrite: Boolean, append: Boolean): String {
        val file = resolve(path)
        if (file.isDirectory) throw ToolError("this is a folder: $path")
        refuseDocument(file)
        val old = if (file.exists()) (if (overwrite && !append) null else load(file)) else null
        if (file.exists() && !overwrite && !append) {
            throw ToolError("the file already exists: ${file.path}. Pass overwrite=true to replace it, append=true to add to its end, or use fs_replace")
        }
        var text = if (file.extension.lowercase() in setOf("md", "markdown")) content else stripFence(content)
        if (text.isNotEmpty() && !text.endsWith("\n")) text += "\n"
        val backup = if (file.exists() && !append) backup(file) else null
        if (append && old != null) {
            save(file, old.text + (if (old.text.isEmpty() || old.text.endsWith("\n")) "" else "\n") + text, old.charset)
        } else {
            file.parentFile?.mkdirs()
            save(file, text, Charsets.UTF_8)
        }
        return "Done: ${if (append && old != null) "added to" else "wrote"} ${file.path} (${file.length()} bytes)." +
            if (backup != null) " Backup of the old file: ${backup.path}." else ""
    }

    fun replace(path: String, old: String, new: String): String {
        if (old.isEmpty()) throw ToolError("old is empty. Pass the exact text fragment to replace")
        if (old == new) throw ToolError("old and new are the same, nothing to change")
        val file = existing(path)
        refuseDocument(file)
        val loaded = load(file)
        val crlf = "\r\n" in loaded.text && "\n" !in loaded.text.replace("\r\n", "")
        fun plain(s: String) = if (crlf) s.replace("\r\n", "\n") else s
        val text = plain(loaded.text)
        val wanted = plain(old)
        val at = text.indexOf(wanted)
        if (at < 0) throw ToolError("the fragment old was not found in the file (case, spaces and line breaks count). Check the exact text with fs_read")
        if (text.indexOf(wanted, at + 1) >= 0) throw ToolError("the fragment old occurs more than once. Add surrounding text to make it unique")
        var updated = text.substring(0, at) + plain(new) + text.substring(at + wanted.length)
        if (crlf) updated = updated.replace("\n", "\r\n")
        val backup = backup(file)
        save(file, updated, loaded.charset)
        val line = text.substring(0, at).count { it == '\n' } + 1
        return "Done: replaced 1 occurrence in ${file.path} (line $line). Backup of the original file: ${backup.path}."
    }

    // --- inside ---

    private fun document(file: File): String {
        if (file.length() > MAX_DOCUMENT_BYTES) throw ToolError("the document is too large (over ${MAX_DOCUMENT_BYTES / 1_000_000} MB)")
        val key = "${file.path}|${file.lastModified()}|${file.length()}"
        lastDocument?.let { (known, text) -> if (known == key) return text }
        val text = if (file.extension.equals("pdf", ignoreCase = true)) pdfText(file) else Docx.text(file)
        lastDocument = key to text
        return text
    }

    private fun refuseDocument(file: File) {
        if (isDocument(file.name)) throw ToolError("PDF and Word files can only be read, not written. Write a .md or .txt file instead")
    }

    private class Loaded(val text: String, val charset: Charset)

    private fun existing(path: String): File {
        val file = resolve(path)
        if (!file.exists()) throw ToolError("file not found: $path. Find it with fs_list or fs_search")
        if (file.isDirectory) throw ToolError("this is a folder, not a file: $path")
        return file
    }

    private fun load(file: File): Loaded {
        if (file.length() > MAX_BYTES) throw ToolError("the file is too large (over ${MAX_BYTES / 1024} KB): ${file.path}")
        val raw = try {
            file.readBytes()
        } catch (e: IOException) {
            throw ToolError("the file cannot be read: ${e.message}")
        }
        if (raw.any { it == 0.toByte() }) throw ToolError("the file is binary, not text: ${file.path}")
        return try {
            val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            Loaded(decoder.decode(ByteBuffer.wrap(raw)).toString(), Charsets.UTF_8)
        } catch (_: CharacterCodingException) {
            Loaded(String(raw, CP1251), CP1251) // the usual encoding of old Russian files, as in SaiHarness
        }
    }

    private fun backup(file: File): File {
        val target = generateSequence(0) { it + 1 }
            .map { File(file.parentFile, file.name + ".bak" + if (it == 0) "" else "$it") }.first { !it.exists() }
        try {
            file.copyTo(target)
        } catch (e: IOException) {
            target.delete()
            throw ToolError("the backup could not be written, the file was not changed: ${e.message}")
        }
        return target
    }

    /** Through a temporary file, so the target is either entirely old or entirely new. */
    private fun save(file: File, text: String, charset: Charset) {
        if (!charset.newEncoder().canEncode(text)) throw ToolError("the text has characters that the file's encoding (${charset.name()}) cannot store; nothing was changed")
        val temp = File(file.parentFile, file.name + ".sai-tmp")
        try {
            temp.writeBytes(text.toByteArray(charset))
            replaceFile(temp, file)
        } catch (e: IOException) {
            temp.delete()
            throw ToolError("writing failed, the file was not changed: ${e.message}")
        }
    }

    private fun stripFence(text: String): String {
        val lines = text.trim().lines()
        val wrapped = lines.size >= 2 && lines.first().matches(Regex("```[\\w+-]*")) && lines.last() == "```"
        return if (wrapped) lines.subList(1, lines.size - 1).joinToString("\n") else text
    }

    companion object {
        const val CHUNK = 10_500
        const val MAX_BYTES = 2_000_000L
        const val MAX_DOCUMENT_BYTES = 50_000_000L
        const val MAX_LIST = 300
        const val MAX_MATCHES = 50
        private val CP1251: Charset = Charset.forName("windows-1251")
        private val IGNORED = setOf(".git", "node_modules", "__pycache__", ".venv", ".gradle", "build")
    }
}

/** Formats that are read through their text. */
fun isDocument(name: String) = name.substringAfterLast('.', "").lowercase() in setOf("pdf", "docx")

internal fun replaceFile(from: File, to: File) {
    java.nio.file.Files.move(
        from.toPath(), to.toPath(),
        java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
    )
}
