package io.saipocket.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.TimeUnit

/** [seesImages] is null when the server does not say. */
class ModelInfo(val contextLimit: Int?, val seesImages: Boolean?)

data class ToolCall(val id: String, val name: String, val arguments: String)

sealed interface StreamEvent {
    data class Content(val text: String) : StreamEvent
    data class Reasoning(val text: String) : StreamEvent
    data class Notice(val text: String) : StreamEvent
    data class ToolCalls(val calls: List<ToolCall>) : StreamEvent
    data class Usage(val promptTokens: Int, val completionTokens: Int) : StreamEvent

    /** The reply was cut off by the token limit. */
    data object Cut : StreamEvent
}

/** The model behind the agent loop; tests replace it with a script. Blocking. */
fun interface ChatModel {
    fun stream(messages: List<JsonObject>, tools: JsonArray?, cancel: Cancellation, onEvent: (StreamEvent) -> Unit)
}

/** An OpenAI-compatible server (LM Studio, llama-server, vLLM). Every call blocks: run it off the main thread. */
class LlmClient(private val baseUrl: String, private val apiKey: String) {

    // LM Studio sends nothing while the model writes a tool call, so a silent stream may live for minutes.
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(STREAM_SILENCE_MINUTES, TimeUnit.MINUTES)
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false) // a redirected POST turns into a GET; better to tell the user the right address
        .retryOnConnectionFailure(true)
        .build()
    private val quick = http.newBuilder().readTimeout(8, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS).build()

    private fun request(url: String) = Request.Builder().url(url).apply {
        if (apiKey.isNotBlank()) header("Authorization", "Bearer ${apiKey.trim()}")
    }

    fun listModels(): List<String> {
        val body = try {
            quick.newCall(request("$baseUrl/models").build()).execute().use { r ->
                if (!r.isSuccessful) throw LlmException(errorText(r))
                r.body.string()
            }
        } catch (e: IOException) {
            throw LlmException(networkError(e))
        }
        val data = parseObject(body)?.arr("data") ?: throw LlmException("This address answers, but not like an OpenAI-compatible server")
        return data.mapNotNull { (it as? JsonObject)?.str("id") }.sorted()
    }

    /** What the server tells about the model. Never throws. */
    fun modelInfo(model: String): ModelInfo {
        val root = baseUrl.removeSuffix("/v1")
        fun models(url: String): List<JsonObject>? = runCatching {
            quick.newCall(request(url).build()).execute().use { r ->
                if (r.isSuccessful) parseObject(r.body.string())?.arr("data")?.mapNotNull { it as? JsonObject } else null
            }
        }.getOrNull()
        models("$root/api/v0/models")?.firstOrNull { it.str("id") == model }?.let { m ->
            val limit = if (m.str("state") == "loaded") m.int("loaded_context_length")?.takeIf { it > 0 } else null
            return ModelInfo(limit, when (m.str("type")) { "vlm" -> true; "llm" -> false; else -> null })
        }
        val m = models("$baseUrl/models")?.firstOrNull { it.str("id") == model }
        return ModelInfo((m?.int("context_length") ?: m?.int("max_model_len"))?.takeIf { it > 0 }, null)
    }

    /** [thinking] false asks the server to answer at once; one that does not know the switch either ignores it or is asked again without it. */
    fun chatModel(model: String, temperature: Double, maxTokens: Int, thinking: Boolean = true): ChatModel {
        var quick = !thinking
        return ChatModel { messages, tools, cancel, onEvent ->
            try {
                stream(model, temperature, maxTokens, messages, tools, quick, cancel, onEvent)
            } catch (e: UnknownSwitch) {
                quick = false
                stream(model, temperature, maxTokens, messages, tools, false, cancel, onEvent)
            }
        }
    }

    private class UnknownSwitch : Exception()

    private fun stream(
        model: String, temperature: Double, maxTokens: Int, messages: List<JsonObject>, tools: JsonArray?,
        noThinking: Boolean, cancel: Cancellation, onEvent: (StreamEvent) -> Unit,
    ) {
        val body = buildJsonObject {
            put("model", model)
            put("messages", JsonArray(messages))
            put("temperature", temperature)
            if (maxTokens > 0) put("max_tokens", maxTokens)
            put("stream", true)
            if (noThinking) putJsonObject("chat_template_kwargs") { put("enable_thinking", false) }
            putJsonObject("stream_options") { put("include_usage", true) }
            if (tools != null) {
                put("tools", tools)
                put("tool_choice", "auto")
            }
        }
        val call = http.newCall(
            request("$baseUrl/chat/completions").header("Accept", "text/event-stream")
                .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        )
        val calls = sortedMapOf<Int, PartialCall>()
        var finished = false
        try {
            cancel.during({ call.cancel() }) {
                call.execute().use { r ->
                    if (noThinking && r.code in setOf(400, 422)) throw UnknownSwitch()
                    if (!r.isSuccessful) throw LlmException(errorText(r))
                    val source = r.body.source()
                    var checkedModel = false
                    while (!cancel.isCancelled) {
                        val line = source.readUtf8Line() ?: break
                        if (!line.startsWith("data:")) continue
                        val payload = line.substring(5).trim()
                        if (payload == "[DONE]") {
                            finished = true
                            break
                        }
                        val chunk = parseObject(payload) ?: continue
                        chunk["error"]?.let { e -> throw LlmException((e as? JsonObject)?.str("message") ?: e.text() ?: e.toString()) }
                        chunk.obj("usage")?.let { u ->
                            u.int("prompt_tokens")?.let { onEvent(StreamEvent.Usage(it, u.int("completion_tokens") ?: 0)) }
                        }
                        val actual = chunk.str("model")
                        if (!checkedModel && actual != null) {
                            checkedModel = true
                            if (actual != model) onEvent(StreamEvent.Notice("Model \"$actual\" answered instead of \"$model\""))
                        }
                        for (c in chunk.arr("choices").orEmpty()) {
                            val choice = c as? JsonObject ?: continue
                            val delta = choice.obj("delta")
                            if (delta != null) {
                                val thought = delta.str("reasoning_content") ?: delta.str("reasoning")
                                if (!thought.isNullOrEmpty()) onEvent(StreamEvent.Reasoning(thought))
                                delta.str("content")?.takeIf { it.isNotEmpty() }?.let { onEvent(StreamEvent.Content(it)) }
                                for (t in delta.arr("tool_calls").orEmpty()) (t as? JsonObject)?.let { accumulate(calls, it) }
                            }
                            val reason = choice.str("finish_reason")
                            if (reason != null) finished = true
                            if (reason == "length") onEvent(StreamEvent.Cut)
                        }
                    }
                }
            }
        } catch (e: IOException) {
            if (cancel.isCancelled) return
            throw LlmException(networkError(e))
        }
        if (cancel.isCancelled) return
        // a proxy may close the stream quietly; half a tool call must not be executed as if it were whole
        if (!finished) throw LlmException("The connection closed before the reply was finished")
        if (calls.isNotEmpty()) onEvent(StreamEvent.ToolCalls(calls.values.map { ToolCall(it.id, it.name.toString(), it.arguments.toString()) }))
    }

    private class PartialCall(var id: String) {
        val name = StringBuilder()
        val arguments = StringBuilder()
    }

    private fun accumulate(calls: MutableMap<Int, PartialCall>, delta: JsonObject) {
        val index = delta.int("index") ?: calls.size
        val entry = calls.getOrPut(index) { PartialCall("call_${index}_" + UUID.randomUUID().toString().take(8)) }
        delta.str("id")?.takeIf { it.isNotEmpty() }?.let { entry.id = it }
        val fn = delta.obj("function") ?: return
        fn.str("name")?.let { entry.name.append(it) }
        when (val a = fn["arguments"]) {
            is JsonObject -> entry.arguments.append(a.toString()) // some servers send an object instead of text
            is JsonPrimitive -> a.text()?.let { entry.arguments.append(it) }
            else -> Unit
        }
    }

    private fun errorText(r: Response): String {
        val code = r.code
        if (code in 300..399) {
            val target = r.header("Location")?.substringBefore('?').orEmpty()
            return "The server redirects to $target. Use that address, or check the tunnel's login settings"
        }
        val message = runCatching {
            val body = parseObject(r.body.string())
            body?.obj("error")?.str("message") ?: body?.str("error") ?: body?.str("message")
        }.getOrNull()
        return when (code) {
            401, 403 -> "The server rejected the API key ($code)"
            502, 503, 521, 522, 523, 530 -> "The tunnel works, but the model server behind it does not answer ($code)"
            504, 524 -> "The tunnel gave up waiting for the model ($code). Use a shorter context, or the server's IP address at home"
            else -> "Server error $code" + if (message != null) ": $message" else ""
        }
    }

    private fun networkError(e: IOException): String = when (e) {
        is SocketTimeoutException -> "No answer from $baseUrl in time"
        is java.net.UnknownHostException -> "Cannot find the server ${baseUrl.substringAfter("://").substringBefore('/')}"
        is java.net.ConnectException -> "Cannot reach $baseUrl"
        is javax.net.ssl.SSLException -> "Secure connection failed: ${e.message}"
        else -> "Connection lost: ${e.message ?: e.javaClass.simpleName}"
    }

    companion object {
        const val STREAM_SILENCE_MINUTES = 20L
    }
}
