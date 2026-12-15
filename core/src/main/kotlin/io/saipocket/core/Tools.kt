package io.saipocket.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** A refusal or failure the model should read and react to. */
class ToolError(message: String) : Exception(message)

/** type: string | integer | boolean */
class Param(val name: String, val type: String, val description: String, val required: Boolean = true)

class ToolArgs(private val values: Map<String, JsonPrimitive>) {
    fun text(name: String, default: String = ""): String = values[name]?.content ?: default
    fun int(name: String, default: Int): Int = values[name]?.content?.toIntOrNull() ?: default
    fun flag(name: String, default: Boolean = false): Boolean = values[name]?.content?.toBooleanStrictOrNull() ?: default
}

/** [readOnly] tools run without asking, the others need the user's approval. */
class Tool(
    val name: String,
    val description: String,
    val readOnly: Boolean,
    val params: List<Param>,
    /** Whether this very call needs the approval. */
    val asks: (ToolArgs) -> Boolean = { !readOnly },
    val run: (ToolArgs, Cancellation) -> String,
)

fun interface Approver {
    /** Blocks until the user decides. */
    fun approve(tool: Tool, args: ToolArgs): Boolean
}

/** Runs the model's calls. Always returns text: an error is text too, so the model can correct itself. One per reply. */
class ToolRouter(private val tools: List<Tool>, private val approver: Approver) {
    /** Set when a call was blocked for repeating itself; the agent loop then asks for a summary without tools. */
    var stuck: String? = null
        private set
    var stuckByRepeat = false
        private set
    private val errors = HashMap<String, Pair<String, Int>>()
    private val repeats = HashMap<String, Pair<String, Int>>()

    val schema: JsonArray = buildJsonArray {
        for (t in tools) addJsonObject {
            put("type", "function")
            putJsonObject("function") {
                put("name", t.name)
                put("description", t.description)
                putJsonObject("parameters") {
                    put("type", "object")
                    putJsonObject("properties") {
                        for (p in t.params) putJsonObject(p.name) {
                            put("type", p.type)
                            put("description", p.description)
                        }
                    }
                    putJsonArray("required") { t.params.filter { it.required }.forEach { add(it.name) } }
                }
            }
        }
    }

    fun handle(name: String, arguments: String, cancel: Cancellation): String {
        val tool = tools.firstOrNull { it.name.equals(name.trim().substringAfterLast('.'), ignoreCase = true) }
            ?: return ERROR_PREFIX + "there is no tool \"$name\". Available: ${tools.joinToString { it.name }}."
        val raw = if (arguments.isBlank()) JsonObject(emptyMap()) else parseObject(arguments)
            ?: return fail(tool.name, "the arguments are not a valid JSON object. If the text was long, the reply may have been cut off: write it in smaller parts.")
        val problems = ArrayList<String>()
        val args = readArguments(tool, raw, problems)
        if (problems.isNotEmpty()) return fail(tool.name, "invalid arguments: " + problems.joinToString("; "))

        errors[tool.name]?.let { (text, count) ->
            if (count >= REPEAT_ERROR_BLOCK - 1) {
                stuck = tool.name
                return ERROR_PREFIX + "${tool.name} was not called: it has already returned the same error $count times in a row " +
                    "($text). Do not call it again: tell the user what went wrong."
            }
        }
        val key = tool.name + " " + args.second
        repeats[key]?.let { (_, count) ->
            if (count >= REPEAT_CALL_BLOCK - 1) {
                stuck = tool.name
                stuckByRepeat = true
                return ERROR_PREFIX + "${tool.name} was not called: you already made exactly this call $count times and got the same " +
                    "result. Tell the user what you found and what is still unclear."
            }
        }
        if (tool.asks(args.first) && !approver.approve(tool, args.first)) {
            return "The user declined the call to ${tool.name}. Do not repeat it unless asked again."
        }
        val text = try {
            tool.run(args.first, cancel)
        } catch (e: ToolError) {
            return fail(tool.name, e.message.orEmpty())
        } catch (e: Exception) {
            return fail(tool.name, "${e.javaClass.simpleName}: ${e.message}")
        }
        errors.remove(tool.name)
        val cut = if (text.length <= MAX_RESULT_CHARS) text.ifEmpty { "(empty result)" }
        else text.take(MAX_RESULT_CHARS) + "\n[truncated: showing $MAX_RESULT_CHARS of ${text.length} characters]"
        return countRepeat(key, tool.name, cut)
    }

    private fun readArguments(tool: Tool, raw: JsonObject, problems: MutableList<String>): Pair<ToolArgs, String> {
        val out = sortedMapOf<String, JsonPrimitive>()
        for (p in tool.params) {
            val value = raw[p.name]
            if (value == null || value is JsonNull) {
                if (p.required) problems += "${p.name} is required"
                continue
            }
            val converted = convert(p.type, value)
            if (converted == null) problems += "${p.name} must be of type ${p.type}" else out[p.name] = converted
        }
        val unknown = raw.keys - tool.params.map { it.name }.toSet()
        if (unknown.isNotEmpty()) problems += "unknown: ${unknown.joinToString()} (allowed: ${tool.params.joinToString { it.name }})"
        return ToolArgs(out) to JsonObject(out).toString()
    }

    /** Small models mix up types ("5", true as text): forgive what is unambiguous. */
    private fun convert(type: String, value: JsonElement): JsonPrimitive? {
        val text = (value as? JsonPrimitive)?.content
        return when (type) {
            "integer" -> text?.trim()?.toDoubleOrNull()?.takeIf { it % 1.0 == 0.0 && it in -2.0e9..2.0e9 }?.let { JsonPrimitive(it.toInt()) }
            "boolean" -> text?.trim()?.lowercase()?.toBooleanStrictOrNull()?.let { JsonPrimitive(it) }
            else -> JsonPrimitive(text ?: value.toString())
        }
    }

    private fun fail(tool: String, text: String): String {
        val short = text.take(160)
        val last = errors[tool]
        val count = if (last?.first == short) last.second + 1 else 1
        errors[tool] = short to count
        val hint = if (count >= 2) "\nThis is the same $tool error $count times in a row. Do not repeat the call: tell the user, or do it another way." else ""
        return ERROR_PREFIX + text + hint
    }

    private fun countRepeat(key: String, tool: String, result: String): String {
        val last = repeats[key]
        val count = if (last?.first == result) last.second + 1 else 1
        repeats[key] = result to count
        return if (count < 2) result else result + "\n[Note: you have now made exactly this $tool call $count times and got the same " +
            "result each time. Use this result, try a different approach, or answer the user.]"
    }

    companion object {
        const val MAX_RESULT_CHARS = 12_000
        const val REPEAT_ERROR_BLOCK = 3
        const val REPEAT_CALL_BLOCK = 4
    }
}

// --- calls written as text ---

private val TEXT_CALL = Regex("""<tool_call>\s*(.*?)\s*(?:</tool_call>|\z)""", RegexOption.DOT_MATCHES_ALL)
private val XML_FUNCTION = Regex("""<function=([^>\s]+)\s*>(.*?)(?:</function\s*>|\z)""", RegexOption.DOT_MATCHES_ALL)
private val XML_PARAMETER =
    Regex("""<parameter=([^>\s]+)\s*>(.*?)(?:</parameter>|(?=<parameter=)|(?=</function)|\z)""", RegexOption.DOT_MATCHES_ALL)

/**
 * Tool calls the model wrote into the answer itself instead of making a real call (Qwen does that, and the server does
 * not recognize them). Returns the text before the first call and the calls; without calls the text is unchanged.
 * Parameters stay text, the router converts them by the tool's own types.
 */
fun parseTextToolCalls(content: String): Pair<String, List<ToolCall>> {
    val start = content.indexOf("<tool_call>")
    if (start < 0) return content to emptyList()
    val calls = ArrayList<ToolCall>()
    for (m in TEXT_CALL.findAll(content.substring(start))) {
        val block = m.groupValues[1]
        val id = "text-call-${calls.size + 1}"
        if (block.startsWith("{")) {
            val data = parseObject(block) ?: continue
            val name = data.str("name") ?: continue
            calls += ToolCall(id, name, data.obj("arguments")?.toString() ?: data.str("arguments") ?: "{}")
        } else {
            val fn = XML_FUNCTION.find(block) ?: continue
            val args = XML_PARAMETER.findAll(fn.groupValues[2])
                .associate { it.groupValues[1].trim() to JsonPrimitive(it.groupValues[2].removePrefix("\n").removeSuffix("\n")) }
            calls += ToolCall(id, fn.groupValues[1].trim(), JsonObject(args).toString())
        }
    }
    return if (calls.isEmpty()) content to calls else content.substring(0, start).trimEnd() to calls
}

/** Arguments as they may go back in the history: broken JSON from a cut-off call makes llama-server reject the request. */
internal fun historyArguments(arguments: String): String = if (parseObject(arguments) != null) arguments else "{}"
