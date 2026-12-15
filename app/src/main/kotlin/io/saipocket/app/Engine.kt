package io.saipocket.app

import android.app.Application
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.system.Os
import android.system.OsConstants
import androidx.core.content.FileProvider
import io.saipocket.core.AgentListener
import io.saipocket.core.AgentLoop
import io.saipocket.core.Cancellation
import io.saipocket.core.Chat
import io.saipocket.core.ChatInfo
import io.saipocket.core.ChatStore
import io.saipocket.core.FileTools
import io.saipocket.core.LlmClient
import io.saipocket.core.LlmException
import io.saipocket.core.MEMORY_FILE
import io.saipocket.core.MEMORY_MAX_CHARS
import io.saipocket.core.Row
import io.saipocket.core.Searx
import io.saipocket.core.ShellJobs
import io.saipocket.core.ToolCall
import io.saipocket.core.ToolOutcome
import io.saipocket.core.ToolRouter
import io.saipocket.core.WebTools
import io.saipocket.core.historyMessages
import io.saipocket.core.isDocument
import io.saipocket.core.isImage
import io.saipocket.core.systemPrompt
import io.saipocket.core.toolbox
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonArray
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.concurrent.thread

class SaiApp : Application() {
    val engine by lazy { Engine(this) }
}

/** A tool call waiting for Allow or Deny. */
class Pending(val tool: String, val arguments: List<Pair<String, String>>, internal val answer: CompletableFuture<Boolean>)

data class UiState(
    val chats: List<ChatInfo> = emptyList(),
    val chatId: String? = null,
    val rows: List<Row> = emptyList(),
    val live: String = "",
    val liveReasoning: String = "",
    val running: Boolean = false,
    val status: String = "",
    val pending: Pending? = null,
    val usedTokens: Int = 0,
    val contextLimit: Int? = null,
    /** Files added to the message that is being written. */
    val draft: List<String> = emptyList(),
    val draftNote: String = "",
)

/** Holds the current chat and runs one reply at a time on its own thread; the window only shows [state]. */
class Engine(private val app: Application) {
    val settings = Settings(app)
    private val store = ChatStore(File(app.filesDir, "chats"))
    private val mutable = MutableStateFlow(UiState(chats = store.list()))
    val state: StateFlow<UiState> = mutable.asStateFlow()
    private var cancel: Cancellation? = null

    private val shell = ShellJobs(
        "/system/bin/sh", mapOf("HOME" to workspace().path, "TMPDIR" to app.cacheDir.path, "TERM" to "dumb"),
        killGroup = { Os.kill(-it, OsConstants.SIGKILL) },
    )

    /** Android throws here while no shared storage is mounted. */
    fun sharedStorage(): Boolean = runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)

    fun workspace(): File {
        val folder = if (sharedStorage()) File(Environment.getExternalStorageDirectory(), "SaiPocket")
        else app.getExternalFilesDir("workspace") ?: File(app.filesDir, "workspace")
        folder.mkdirs()
        return folder
    }

    // the same folder is visible under several paths
    private fun privateFolders() = listOf(app.applicationInfo.dataDir, "/data/data/${app.packageName}", "/data/user/0/${app.packageName}",
        app.createDeviceProtectedStorageContext().dataDir.path).distinct().map(::File)

    // --- chats (not while a reply is running) ---

    fun newChat() {
        if (!state.value.running) mutable.update { UiState(chats = it.chats, draft = it.draft) }
    }

    fun openChat(id: String) {
        if (state.value.running) return
        val chat = store.load(id) ?: return
        mutable.update { UiState(chats = it.chats, chatId = id, rows = chat.rows, draft = it.draft) }
    }

    fun deleteChat(id: String) {
        if (state.value.running) return
        store.delete(id)
        mutable.update { if (it.chatId == id) UiState(chats = store.list(), draft = it.draft) else it.copy(chats = store.list()) }
    }

    // --- attachments ---

    fun attach(uris: List<Uri>) {
        if (uris.isEmpty()) return
        mutable.update { it.copy(draftNote = "Adding…") }
        thread(name = "attach") {
            val notes = ArrayList<String>()
            for (uri in uris) try {
                val file = Attachments.import(app, uri, File(workspace(), "attachments"))
                if (!isImage(file.path) && !isDocument(file.name) && !Attachments.isText(file)) {
                    notes += "${file.name}: the agent cannot read this format, only text, PDF, Word (.docx) and pictures"
                }
                mutable.update { it.copy(draft = it.draft + file.path) }
            } catch (e: Exception) {
                notes += e.message ?: e.javaClass.simpleName
            }
            mutable.update { it.copy(draftNote = notes.joinToString("\n")) }
        }
    }

    /** Takes a file back out of the message; the copy in the workspace goes too. */
    fun detach(path: String) {
        if (path !in state.value.draft) return
        mutable.update { it.copy(draft = it.draft - path, draftNote = "") }
        File(path).delete()
    }

    /** Where the camera app puts the next photo. */
    fun newPhoto(): Uri {
        val folder = File(app.cacheDir, "camera").apply { mkdirs() }
        folder.listFiles()?.forEach { it.delete() } // the earlier ones are already copied
        val name = "photo-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".jpg"
        return FileProvider.getUriForFile(app, app.packageName + ".files", File(folder, name))
    }

    // --- a reply ---

    fun search(): Searx? = settings.searchUrl.takeIf { it.isNotEmpty() }?.let { Searx(it, settings.key(Settings.SEARCH_ID), settings.key(Settings.SEARCH_SECRET)) }

    /** Returns why the message cannot be sent, or null when the reply has started. */
    @Synchronized
    fun send(text: String): String? {
        if (state.value.running) return "Wait for the current reply"
        val files = state.value.draft
        if (text.isBlank() && files.isEmpty()) return "Write a message first"
        val connection = settings.current ?: return "Add a server in Setup first"
        if (connection.model.isBlank()) return "Choose a model in Setup first"
        val key = settings.key(connection.id)
        if (key.isEmpty() && settings.hasKey(connection.id)) return "The saved API key can no longer be opened. Type it again in Setup"

        val stop = Cancellation()
        cancel = stop
        val id = state.value.chatId ?: UUID.randomUUID().toString()
        mutable.update {
            it.copy(chatId = id, rows = it.rows + Row("user", text.trim(), attachments = files), draft = it.draft - files.toSet(), draftNote = "",
                live = "", liveReasoning = "", running = true, status = "Connecting…")
        }
        save()
        AgentService.start(app)
        thread(name = "agent") { reply(LlmClient(connection.url, key), connection.model, stop) }
        return null
    }

    fun stop() {
        cancel?.cancel()
        mutable.update { if (it.running) it.copy(status = "Stopping…") else it }
    }

    fun decide(pending: Pending, allow: Boolean) {
        pending.answer.complete(allow)
    }

    private fun reply(client: LlmClient, model: String, stop: Cancellation) {
        var loop: AgentLoop? = null
        var problem: String? = null
        var withPictures = false
        try {
            val options = settings.options
            val info = client.modelInfo(model)
            val limit = info.contextLimit
            val rows = state.value.rows
            if (info.seesImages == false && rows.last { it.role == "user" }.attachments.any { isImage(it) }) {
                mutable.update { it.copy(rows = it.rows + Row("note", "$model cannot see pictures. Choose a vision model in Setup")) }
            }
            mutable.update { it.copy(contextLimit = limit, status = "Thinking…") }
            val workspace = workspace()
            val router = ToolRouter(toolbox(FileTools(workspace, privateFolders()) { Pdf.text(app, it) }, shell, WebTools(search(), rows))) { tool, args ->
                ask(Pending(tool.name, tool.params.map { it.name to args.text(it.name) }.filter { it.second.isNotEmpty() }, CompletableFuture()), stop)
            }
            val device = "Android ${Build.VERSION.RELEASE}, ${Build.MANUFACTURER} ${Build.MODEL}"
            val request = listOf(AgentLoop.message("system", systemPrompt(options.prompt, workspace.path, device, sharedStorage(), memory(workspace)))) +
                historyMessages(rows, info.seesImages != false) { path -> Attachments.dataUrl(path)?.also { withPictures = true } }
            loop = AgentLoop(client.chatModel(model, options.temperature, options.maxTokens), router, options.maxSteps, options.maxTokens, limit, stop, Listener())
            loop.run(request)
        } catch (e: LlmException) {
            problem = e.message + if (withPictures && e.message.orEmpty().startsWith("Server error")) ".\nIf this model cannot see pictures, choose a vision model in Setup or start a new chat" else ""
        } catch (e: Throwable) { // the reply must end visibly whatever happens
            problem = "${e.javaClass.simpleName}: ${e.message}"
        }
        val content = loop?.content.orEmpty()
        val reasoning = loop?.reasoning.orEmpty()
        val tail = ArrayList<Row>()
        if (content.isNotBlank() || reasoning.isNotBlank()) tail += Row("assistant", content, reasoning)
        when {
            stop.isCancelled -> tail += Row("note", "Stopped")
            problem != null -> tail += Row("note", problem)
            content.isBlank() -> tail += Row("note", "The model returned an empty reply")
        }
        mutable.update { it.copy(rows = it.rows + tail, live = "", liveReasoning = "", running = false, status = "", pending = null) }
        runCatching { save() }
    }

    /** memory.md goes into every request whole; a file grown too long is cut and the agent is told so. */
    private fun memory(workspace: File): String {
        val text = runCatching { File(workspace, MEMORY_FILE).readText() }.getOrDefault("")
        return if (text.length <= MEMORY_MAX_CHARS) text
        else text.take(MEMORY_MAX_CHARS) + "\n[файл памяти длиннее $MEMORY_MAX_CHARS знаков, дальше не показано: предложи Саю его почистить]"
    }

    private fun ask(pending: Pending, stop: Cancellation): Boolean {
        mutable.update { it.copy(pending = pending, status = "Waiting for your approval") }
        try {
            return stop.during({ pending.answer.complete(false) }) { pending.answer.get() }
        } finally {
            mutable.update { it.copy(pending = null, status = "Running ${pending.tool}…") }
        }
    }

    private inner class Listener : AgentListener {
        override fun onContent(text: String) = mutable.update { it.copy(live = it.live + text, status = "Answering…") }
        override fun onReasoning(text: String) = mutable.update { it.copy(liveReasoning = it.liveReasoning + text, status = "Thinking…") }
        override fun onNotice(text: String) = mutable.update { it.copy(rows = it.rows + Row("note", text)) }
        override fun onToolStart(call: ToolCall) = mutable.update { it.copy(status = "Running ${call.name}…") }
        override fun onUsage(promptTokens: Int, completionTokens: Int) = mutable.update { it.copy(usedTokens = promptTokens + completionTokens) }

        override fun onRound(content: String, reasoning: String, calls: JsonArray, outcomes: List<ToolOutcome>) {
            val added = listOf(Row("assistant", content, reasoning, calls)) + outcomes.map {
                Row("tool", it.result, toolCallId = it.call.id, toolName = it.call.name, toolArguments = it.call.arguments)
            }
            mutable.update { it.copy(rows = it.rows + added, live = "", liveReasoning = "", status = "Thinking…") }
            save()
        }
    }

    private fun save() {
        val s = state.value
        val id = s.chatId ?: return
        val title = s.rows.firstOrNull { it.role == "user" }?.let { r -> r.content.lineSequence().first().ifBlank { r.attachments.firstOrNull()?.let { File(it).name } } }?.take(60).orEmpty()
        store.save(Chat(id, title, System.currentTimeMillis(), s.rows))
        mutable.update { it.copy(chats = store.list()) }
    }
}
