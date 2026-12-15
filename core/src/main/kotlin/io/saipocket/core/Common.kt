package io.saipocket.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.ceil

const val ERROR_PREFIX = "ERROR: "

/** An error the user can be shown as it is. */
class LlmException(message: String) : Exception(message)

/** Stop for one reply: closes whatever is blocking right now (the HTTP stream, a shell wait, a question). */
class Cancellation {
    @Volatile
    var isCancelled = false
        private set
    private val actions = LinkedHashSet<() -> Unit>()

    fun cancel() {
        val todo = synchronized(actions) {
            if (isCancelled) return
            isCancelled = true
            actions.toList().also { actions.clear() }
        }
        todo.forEach { runCatching(it) }
    }

    /** Runs [block]; [onCancel] is called if Stop is pressed meanwhile (or at once if it already was). */
    fun <T> during(onCancel: () -> Unit, block: () -> T): T {
        val already = synchronized(actions) { if (!isCancelled) actions.add(onCancel); isCancelled }
        if (already) runCatching(onCancel)
        try {
            return block()
        } finally {
            synchronized(actions) { actions.remove(onCancel) }
        }
    }
}

// --- JSON ---

internal fun parseObject(text: String?): JsonObject? =
    if (text.isNullOrBlank()) null else runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()

internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
internal fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
internal fun JsonObject.str(key: String): String? = this[key].text()
internal fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.content?.toDoubleOrNull()?.toInt()

internal fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

// --- tokens ---

/** Token estimate without a tokenizer. The coefficients come from SaiHarness, fitted on Qwen and Gemma (about ±15%). */
fun estimateTokens(text: String): Int {
    var total = 0.0
    for (ch in text) {
        total += when {
            ch in 'Ѐ'..'ӿ' -> 0.310
            ch == ' ' || ch == '\t' -> 0.017
            ch == '\n' || ch == '\r' -> 0.637
            ch in 'a'..'z' || ch in 'A'..'Z' -> 0.199
            ch.isDigit() -> 1.244
            ch.code < 128 -> 0.756
            else -> 1.177
        }
    }
    return ceil(total).toInt()
}

/** A rough figure for one picture; the server's own count corrects it. */
const val IMAGE_TOKENS = 1200

fun estimateRequestTokens(messages: List<JsonObject>, tools: JsonArray?): Int {
    var total = 0
    for (m in messages) {
        val parts = m.arr("content")?.mapNotNull { it as? JsonObject }
        total += 4 + if (parts == null) estimateTokens(m.str("content").orEmpty())
        else parts.sumOf { p -> p.str("text")?.let(::estimateTokens) ?: IMAGE_TOKENS }
        m.arr("tool_calls")?.let { total += estimateTokens(it.toString()) }
    }
    if (tools != null) total += estimateTokens(tools.toString())
    return total
}
