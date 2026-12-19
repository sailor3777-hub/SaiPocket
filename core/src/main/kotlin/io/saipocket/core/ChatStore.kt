package io.saipocket.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File

/** One row of a chat. role: user | assistant | tool | note (a note is shown to the user, never sent to the model). */
data class Row(
    val role: String,
    val content: String,
    val reasoning: String = "",
    val toolCalls: JsonArray? = null,
    val toolCallId: String = "",
    val toolName: String = "",
    val toolArguments: String = "",
    /** Full paths of the files the user added to the message. */
    val attachments: List<String> = emptyList(),
    /** The user said it aloud, and the answer is read aloud. */
    val voice: Boolean = false,
)

/** Put before a spoken message. It stays in the history, so the start of the next request does not change and the server keeps its cache. */
const val VOICE_MARK = "[голос]"

private val IMAGE_TYPES = setOf("jpg", "jpeg", "png", "webp")
fun isImage(path: String) = path.substringAfterLast('.', "").lowercase() in IMAGE_TYPES

/** Pictures of this many latest messages go to the model, older ones leave only a note: they are expensive. */
const val HISTORY_IMAGE_MESSAGES = 2

data class Chat(val id: String, val title: String, val updated: Long, val rows: List<Row>)

data class ChatInfo(val id: String, val title: String, val updated: Long)

/**
 * The history as the API wants it. Two user rows in a row (the first one got no answer) become one message.
 * [picture] gives a picture as a data URL, or null if it is gone; without [seesImages] pictures are only mentioned.
 */
fun historyMessages(rows: List<Row>, seesImages: Boolean = true, picture: (String) -> String? = { null }): List<JsonObject> {
    val merged = ArrayList<Row>()
    for (r in rows) {
        val last = merged.lastOrNull()
        if (r.role == "note") continue
        if (r.role == "user" && last?.role == "user") merged[merged.size - 1] = last.copy(
            content = listOf(last.content, r.content).filter { it.isNotBlank() }.joinToString("\n\n"), attachments = last.attachments + r.attachments)
        else merged += r
    }
    val recent = merged.indices.filter { i -> merged[i].attachments.any { isImage(it) } }.takeLast(HISTORY_IMAGE_MESSAGES).toSet()
    val out = ArrayList<JsonObject>()
    for ((i, r) in merged.withIndex()) when (r.role) {
        "user" -> out += userMessage(r, seesImages) { if (seesImages && i in recent) picture(it) else null }
        "assistant" -> if (r.toolCalls != null) out += buildJsonObject {
            put("role", "assistant")
            put("content", r.content)
            put("tool_calls", r.toolCalls)
        } else if (r.content.isNotBlank()) out += AgentLoop.message("assistant", r.content)
        "tool" -> out += AgentLoop.toolMessage(r.toolCallId, r.content)
    }
    return out
}

private fun userMessage(row: Row, seesImages: Boolean, picture: (String) -> String?): JsonObject {
    val urls = ArrayList<String>()
    val lines = row.attachments.map { path ->
        if (!isImage(path)) return@map "[Attached file, read it with fs_read: $path]"
        val url = picture(path)
        if (url != null) urls += url
        when {
            url != null -> "[Attached picture: $path]"
            seesImages -> "[Picture from earlier, not shown again: $path]"
            else -> "[Attached picture, but this model cannot see pictures, tell the user: $path]"
        }
    }
    val text = (listOf(if (row.voice) "$VOICE_MARK ${row.content}" else row.content).filter { it.isNotBlank() } + lines).joinToString("\n")
    if (urls.isEmpty()) return AgentLoop.message("user", text)
    return buildJsonObject {
        put("role", "user")
        putJsonArray("content") {
            addJsonObject {
                put("type", "text")
                put("text", text)
            }
            for (u in urls) addJsonObject {
                put("type", "image_url")
                putJsonObject("image_url") { put("url", u) }
            }
        }
    }
}

/** Chats as one JSON file each, written atomically. */
class ChatStore(private val folder: File) {
    init {
        folder.mkdirs()
    }

    private fun file(id: String): File {
        require(id.matches(Regex("[A-Za-z0-9-]+"))) { "bad chat id" }
        return File(folder, "$id.json")
    }

    @Synchronized
    fun list(): List<ChatInfo> = folder.listFiles { f -> f.extension == "json" }.orEmpty()
        .mapNotNull { f -> load(f.nameWithoutExtension)?.let { ChatInfo(it.id, it.title, it.updated) } }
        .sortedByDescending { it.updated }

    @Synchronized
    fun load(id: String): Chat? {
        val o = runCatching { parseObject(file(id).readText()) }.getOrNull() ?: return null
        val rows = o.arr("rows").orEmpty().mapNotNull { it as? JsonObject }.map { r ->
            Row(
                r.str("role").orEmpty(), r.str("content").orEmpty(), r.str("reasoning").orEmpty(), r.arr("tool_calls"),
                r.str("tool_call_id").orEmpty(), r.str("tool_name").orEmpty(), r.str("tool_arguments").orEmpty(),
                r.arr("attachments").orEmpty().mapNotNull { it.text() }, r.str("voice") == "true",
            )
        }
        return Chat(id, o.str("title").orEmpty(), o.str("updated")?.toLongOrNull() ?: 0, rows)
    }

    @Synchronized
    fun save(chat: Chat) {
        val json = buildJsonObject {
            put("title", chat.title)
            put("updated", chat.updated)
            putJsonArray("rows") {
                for (r in chat.rows) addJsonObject {
                    put("role", r.role)
                    put("content", r.content)
                    if (r.reasoning.isNotEmpty()) put("reasoning", r.reasoning)
                    if (r.toolCalls != null) put("tool_calls", r.toolCalls)
                    if (r.toolCallId.isNotEmpty()) put("tool_call_id", r.toolCallId)
                    if (r.toolName.isNotEmpty()) put("tool_name", r.toolName)
                    if (r.toolArguments.isNotEmpty()) put("tool_arguments", r.toolArguments)
                    if (r.voice) put("voice", true)
                    if (r.attachments.isNotEmpty()) putJsonArray("attachments") { r.attachments.forEach { add(it) } }
                }
            }
        }
        val target = file(chat.id)
        val temp = File(folder, target.name + ".tmp")
        temp.writeText(json.toString())
        replaceFile(temp, target)
    }

    @Synchronized
    fun delete(id: String) {
        file(id).delete()
    }
}

// --- connections ---

/** The key is not here: the app keeps it encrypted, under the connection's id. */
data class Connection(val id: String, val name: String, val url: String, val model: String)

fun encodeConnections(list: List<Connection>): String = buildJsonArray {
    for (c in list) addJsonObject {
        put("id", c.id)
        put("name", c.name)
        put("url", c.url)
        put("model", c.model)
    }
}.toString()

fun decodeConnections(text: String): List<Connection> =
    parseObject("{\"list\":$text}")?.arr("list").orEmpty().mapNotNull { it as? JsonObject }
        .map { Connection(it.str("id").orEmpty(), it.str("name").orEmpty(), it.str("url").orEmpty(), it.str("model").orEmpty()) }
        .filter { it.id.isNotEmpty() }
