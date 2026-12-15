package io.saipocket.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

class ToolOutcome(val call: ToolCall, val result: String)

/** What the loop reports while it works; called on the loop's own thread. */
interface AgentListener {
    fun onContent(text: String) {}
    fun onReasoning(text: String) {}
    fun onNotice(text: String) {}
    fun onToolStart(call: ToolCall) {}

    /** A finished round: the model's text with its calls, and every result. Save it as one piece. */
    fun onRound(content: String, reasoning: String, calls: JsonArray, outcomes: List<ToolOutcome>) {}
    fun onUsage(promptTokens: Int, completionTokens: Int) {}
}

/**
 * One reply of a model with tools: request -> tool calls -> repeat, then a forced summary without tools.
 * Ported from SaiHarness core/agent_loop.py. After [run], [content] and [reasoning] hold the final answer.
 */
class AgentLoop(
    private val model: ChatModel,
    private val router: ToolRouter?,
    private val maxSteps: Int,
    private val maxTokens: Int,
    private val contextLimit: Int?,
    private val cancel: Cancellation,
    private val listener: AgentListener,
) {
    var content = ""
        private set
    var reasoning = ""
        private set
    // room for the reply; maxTokens 0 means the server decides
    private val reserve = if (contextLimit == null) 0 else if (maxTokens > 0) minOf(maxTokens, contextLimit / 4) else contextLimit / 4
    private var scale = 1.0 // our estimate corrected by what the server really counted

    private class Reply(val content: String, val reasoning: String, val calls: List<ToolCall>, val cut: Boolean)

    /** True when the reply is complete, false when it was stopped. Model errors throw [LlmException]. */
    fun run(request: List<JsonObject>): Boolean {
        val messages = request.toMutableList()
        var nudges = 0
        var continues = 0
        var seamless = false // the carried text stopped mid-word: the rest is glued on without a break
        var carryContent = ""
        var carryReasoning = ""
        var step = 0
        while (step < maxSteps) {
            step++
            content = ""
            reasoning = ""
            val reply = ask(messages, router?.schema)
            if (cancel.isCancelled) {
                content = join(carryContent, content)
                reasoning = join(carryReasoning, reasoning)
                return false
            }
            if (reply.calls.isEmpty() && reply.cut && reply.content.isBlank()) {
                listener.onNotice("The model spent the whole reply limit on thinking. Raise the reply limit in Setup")
            }
            if (reply.calls.isEmpty() && reply.cut && reply.content.isNotBlank() && continues < CUT_CONTINUES) {
                continues++
                messages += message("assistant", reply.content)
                messages += message("user", CUT_NUDGE)
                carryContent = glue(carryContent, reply.content, seamless)
                carryReasoning = join(carryReasoning, reply.reasoning.trim())
                seamless = true
                listener.onNotice("The reply hit the length limit, the model goes on")
                continue
            }
            if (reply.calls.isEmpty() && !reply.cut && nudges < COLON_NUDGES && stoppedAtColon(reply.content, reply.reasoning)) {
                nudges++
                messages += message("assistant", reply.content.trim().ifEmpty { reply.reasoning.trim() })
                messages += message("user", COLON_NUDGE)
                carryContent = join(glue(carryContent, "", seamless), reply.content.trim())
                carryReasoning = join(carryReasoning, reply.reasoning.trim())
                seamless = false
                listener.onNotice("The reply stopped after \":\", the model was nudged to continue")
                if (reply.content.isNotBlank()) listener.onContent("\n\n") else listener.onReasoning("\n\n")
                continue
            }
            content = glue(carryContent, reply.content, seamless)
            reasoning = join(carryReasoning, reply.reasoning)
            seamless = false
            carryContent = ""
            carryReasoning = ""
            if (reply.calls.isEmpty() || router == null) {
                settleAnswer(reply.cut)
                return true
            }

            val outcomes = ArrayList<ToolOutcome>()
            for (call in reply.calls) {
                if (cancel.isCancelled) { // the calls before this one did run, so the round is still kept
                    outcomes += ToolOutcome(call, "Not run: the user pressed Stop.")
                    continue
                }
                listener.onToolStart(call)
                outcomes += ToolOutcome(call, router.handle(call.name, call.arguments, cancel))
            }
            val apiCalls = apiCalls(reply.calls)
            messages += buildJsonObject {
                put("role", "assistant")
                put("content", reply.content)
                put("tool_calls", apiCalls)
            }
            outcomes.forEach { messages += toolMessage(it.call.id, it.result) }
            // Saved even when Stop came during the last tool: its work on the phone is done, the chat must show it.
            listener.onRound(content, reasoning, apiCalls, outcomes)
            content = ""
            reasoning = ""
            if (cancel.isCancelled) return false
            if (router.stuck != null) break
        }

        val stuck = router?.stuck
        val nudge = when {
            stuck != null && router.stuckByRepeat -> {
                listener.onNotice("The model keeps repeating the same $stuck call, continuing without tools")
                "You kept making the same $stuck call and kept getting the same result, so tools are now disabled. " +
                    "Reply to the user in plain text: what you found, what works, what does not, and what is still unclear."
            }
            stuck != null -> {
                listener.onNotice("$stuck keeps returning the same error, continuing without tools")
                "The tool $stuck returned the same error several times in a row, so tools are now disabled. " +
                    "Reply to the user in plain text: what worked, what did not, and why."
            }
            else -> {
                listener.onNotice("Reached the step limit ($maxSteps)")
                "You have used up the tool call limit and cannot call tools any more. " +
                    "Reply to the user in plain text: what has been done and what is still left to do."
            }
        }
        messages += message("user", nudge)
        val reply = ask(messages, null)
        content = join(carryContent, reply.content)
        reasoning = join(carryReasoning, reply.reasoning)
        if (cancel.isCancelled) return false
        settleAnswer(reply.cut)
        return true
    }

    /** Qwen sometimes streams its whole answer as reasoning; then that is the answer. */
    private fun settleAnswer(cut: Boolean) {
        if (content.isBlank() && reasoning.isNotBlank() && !cut) {
            content = reasoning.trim()
            reasoning = ""
        }
    }

    private fun ask(messages: List<JsonObject>, tools: JsonArray?): Reply {
        val raw = estimateRequestTokens(messages, tools)
        val estimated = (raw * scale * CONTEXT_SAFETY).toInt()
        if (contextLimit != null && estimated + reserve > contextLimit) {
            throw LlmException("The model's context is full: the request is about $estimated tokens plus up to $reserve for the reply, the limit is $contextLimit. Start a new chat")
        }
        var calls = emptyList<ToolCall>()
        var cut = false
        val text = StringBuilder()
        val thoughts = StringBuilder()
        try {
            model.stream(messages, tools, cancel) { e ->
                when (e) {
                    is StreamEvent.Content -> { text.append(e.text); listener.onContent(e.text) }
                    is StreamEvent.Reasoning -> { thoughts.append(e.text); listener.onReasoning(e.text) }
                    is StreamEvent.Notice -> listener.onNotice(e.text)
                    is StreamEvent.ToolCalls -> calls = e.calls
                    StreamEvent.Cut -> { cut = true; listener.onNotice("Max tokens limit reached, the reply was cut off") }
                    is StreamEvent.Usage -> {
                        if (raw > 0) scale = (e.promptTokens.toDouble() / raw).coerceIn(1.0, 3.0)
                        listener.onUsage(e.promptTokens, e.completionTokens)
                    }
                }
            }
        } finally {
            content = text.toString()
            reasoning = thoughts.toString()
        }
        if (calls.isEmpty() && tools != null) {
            val (before, found) = parseTextToolCalls(content)
            if (found.isNotEmpty()) {
                content = before
                calls = found
            } else if (content.isBlank()) {
                val (thought, hidden) = parseTextToolCalls(reasoning)
                reasoning = thought
                calls = hidden
            }
        }
        return Reply(content, reasoning, calls, cut)
    }

    companion object {
        const val CONTEXT_SAFETY = 1.15
        const val COLON_NUDGES = 3
        const val CUT_CONTINUES = 2
        const val CUT_NUDGE = "Your reply was cut off by the length limit. Continue exactly from the place where it stopped, " +
            "mid-word if needed. Do not repeat anything and do not comment on the break."
        const val COLON_NUDGE = "Your last message ended with a colon, but nothing followed. Continue right now: do what you " +
            "announced (call the tool or write the text you promised). Do not repeat what you already wrote."

        fun stoppedAtColon(content: String, reasoning: String): Boolean {
            val text = content.trim().ifEmpty { reasoning.trim() }
            if (text.endsWith("```")) return false // a code block at the end is a finished answer
            return text.trimEnd('*', '_', '`', ' ', '\n').let { it.endsWith(":") || it.endsWith("：") }
        }

        private fun glue(head: String, tail: String, seamless: Boolean) = if (seamless) head + tail else join(head, tail)

        private fun join(head: String, tail: String) =
            if (head.isEmpty()) tail else if (tail.isEmpty()) head else head + "\n\n" + tail.trimStart('\n')

        fun message(role: String, content: String) = buildJsonObject {
            put("role", role)
            put("content", content)
        }

        fun toolMessage(id: String, content: String) = buildJsonObject {
            put("role", "tool")
            put("tool_call_id", id)
            put("content", content)
        }

        fun apiCalls(calls: List<ToolCall>): JsonArray = buildJsonArray {
            for (c in calls) addJsonObject {
                put("id", c.id)
                put("type", "function")
                putJsonObject("function") {
                    put("name", c.name)
                    put("arguments", historyArguments(c.arguments))
                }
            }
        }
    }
}
