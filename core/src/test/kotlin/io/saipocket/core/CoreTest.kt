package io.saipocket.core

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class ServerUrlTest {
    private fun check(expected: String, raw: String) = assertEquals(expected, ServerUrl.normalize(raw))

    @Test fun addresses() {
        check("http://192.168.1.5:1234/v1", "192.168.1.5")
        check("http://192.168.1.5:8080/v1", " 192.168.1.5:8080 ")
        check("http://claw:1234/v1", "claw")
        check("http://claw.local:1234/v1", "claw.local")
        check("https://llm.example.com/v1", "llm.example.com")
        check("https://llm.example.com/v1", "https://llm.example.com/")
        check("https://llm.example.com/v1", "https://llm.example.com/v1/chat/completions")
        check("https://example.com/custom/v1", "https://example.com/custom/v1/")
        check("http://host:8080/v1", "http://host:8080")
        check("http://host/v1", "http://host")
        check("http://[::1]:1234/v1", "[::1]")
    }

    @Test fun refusals() {
        for (bad in listOf("", "ftp://host", "https://user:pw@host")) assertThrows(IllegalArgumentException::class.java) { ServerUrl.normalize(bad) }
    }

    @Test fun keyExposure() {
        assertFalse(ServerUrl.exposesKey("https://llm.example.com/v1"))
        assertFalse(ServerUrl.exposesKey("http://192.168.1.5:1234/v1"))
        assertTrue(ServerUrl.exposesKey("http://8.8.8.8:1234/v1"))
        assertTrue(ServerUrl.exposesKey("http://llm.example.com/v1"))
    }
}

private fun tool(name: String, readOnly: Boolean = true, run: (ToolArgs) -> String) = Tool(
    name, "test", readOnly,
    listOf(Param("path", "string", "", false), Param("n", "integer", "", false), Param("flag", "boolean", "", false)),
) { a, _ -> run(a) }

class ToolsTest {
    private val cancel = Cancellation()

    @Test fun textCalls() {
        val (text, calls) = parseTextToolCalls("Look:\n<tool_call>\n<function=fs_write>\n<parameter=content>\n{\"a\":  1}\n</parameter>\n<parameter=n>5</parameter>\n</function>\n</tool_call>")
        assertEquals("Look:", text)
        assertEquals("fs_write", calls.single().name)
        assertEquals("{\"a\":  1}", parseObject(calls.single().arguments)!!.str("content"))
        val json = parseTextToolCalls("<tool_call>{\"name\":\"x\",\"arguments\":{\"path\":\"p\"}}</tool_call>").second
        assertEquals("{\"path\":\"p\"}", json.single().arguments)
        assertEquals("plain" to emptyList<ToolCall>(), parseTextToolCalls("plain"))
    }

    @Test fun looseTypesAreConverted() {
        val r = ToolRouter(listOf(tool("t") { "${it.int("n", 0)} ${it.flag("flag")} ${it.text("path")}" }), { _, _ -> true })
        assertEquals("5 true {\"k\":1}", r.handle("t", """{"n":"5","flag":"True","path":{"k":1}}""", cancel))
        assertTrue(r.handle("t", """{"n":"many"}""", cancel).startsWith(ERROR_PREFIX))
        assertTrue(r.handle("t", """{"wrong":1}""", cancel).contains("unknown: wrong"))
        assertTrue(r.handle("t", """{"path":"cut o""", cancel).contains("not a valid JSON"))
        assertTrue(r.handle("nope", "{}", cancel).contains("there is no tool"))
    }

    @Test fun writingAsksReadingDoesNot() {
        var asked = 0
        var ran = 0
        val r = ToolRouter(listOf(tool("w", false) { ran++; "ok" }, tool("r") { "ok" }), { _, _ -> asked++; false })
        assertTrue(r.handle("w", "{}", cancel).contains("declined"))
        assertEquals("ok", r.handle("r", "{}", cancel))
        assertEquals(1, asked)
        assertEquals(0, ran)
    }

    @Test fun repeatedErrorIsBlocked() {
        var runs = 0
        val r = ToolRouter(listOf(tool("t") { runs++; throw ToolError("no") }), { _, _ -> true })
        repeat(3) { r.handle("t", "{\"n\":$it}", cancel) }
        assertEquals(2, runs)
        assertEquals("t", r.stuck)
        assertFalse(r.stuckByRepeat)
    }

    @Test fun repeatedCallIsBlocked() {
        var runs = 0
        val r = ToolRouter(listOf(tool("t") { runs++; "same" }), { _, _ -> true })
        val results = List(4) { r.handle("t", "{}", cancel) }
        assertEquals(3, runs)
        assertTrue(results[1].contains("exactly this"))
        assertTrue(r.stuckByRepeat)
    }
}

class AgentLoopTest {
    private val requests = ArrayList<List<JsonObject>>()
    private val toolSets = ArrayList<JsonArray?>()
    private val rounds = ArrayList<List<ToolOutcome>>()

    private fun loop(
        script: List<List<StreamEvent>>, tools: List<Tool> = listOf(tool("t") { "result" }), steps: Int = 10,
        limit: Int? = null, cancel: Cancellation = Cancellation(),
    ) = AgentLoop(
        { messages, t, _, emit ->
            requests += messages.toList()
            toolSets += t
            script[requests.size - 1].forEach(emit)
        },
        ToolRouter(tools) { _, _ -> true }, steps, 100, limit, cancel,
        object : AgentListener {
            override fun onRound(content: String, reasoning: String, calls: JsonArray, outcomes: List<ToolOutcome>) { rounds += outcomes }
        },
    )

    private val ask = listOf(AgentLoop.message("user", "hi"))
    private fun say(text: String) = StreamEvent.Content(text)
    private fun call(args: String = "{}") = StreamEvent.ToolCalls(listOf(ToolCall("1", "t", args)))

    @Test fun toolThenAnswer() {
        val l = loop(listOf(listOf(say("wait"), call()), listOf(say("done"))))
        assertTrue(l.run(ask))
        assertEquals("done", l.content)
        assertEquals("result", rounds.single().single().result)
        assertEquals(listOf("user", "assistant", "tool"), requests[1].map { it.str("role") })
    }

    @Test fun callHiddenInReasoning() {
        val l = loop(listOf(listOf(StreamEvent.Reasoning("hm <tool_call><function=t></function></tool_call>")), listOf(StreamEvent.Reasoning("the answer"))))
        assertTrue(l.run(ask))
        assertEquals(1, rounds.size)
        assertEquals("the answer", l.content)
    }

    @Test fun colonNudge() {
        val l = loop(listOf(listOf(say("Let me check:")), listOf(say("All fine."))))
        assertTrue(l.run(ask))
        assertEquals("Let me check:\n\nAll fine.", l.content)
        assertEquals(AgentLoop.COLON_NUDGE, requests[1].last().str("content"))
        assertFalse(AgentLoop.stoppedAtColon("Here:\n```\nif x:\n```", ""))
        assertTrue(AgentLoop.stoppedAtColon("**Plan:**", ""))
    }

    @Test fun cutReplyGoesOnSeamlessly() {
        val l = loop(listOf(listOf(say("Первая поло"), StreamEvent.Cut), listOf(say("вина. "), StreamEvent.Cut), listOf(say("Конец."), StreamEvent.Cut)))
        assertTrue(l.run(ask))
        assertEquals("Первая половина. Конец.", l.content)
        assertEquals(3, requests.size) // two continuations, then the cut answer is kept as it is
        assertEquals(AgentLoop.CUT_NUDGE, requests[1].last().str("content"))
        assertEquals("Первая поло", requests[1][1].str("content"))
    }

    @Test fun thinkingThatUsesTheWholeLimitIsNotContinued() {
        val l = loop(listOf(listOf(StreamEvent.Reasoning("hm..."), StreamEvent.Cut)))
        assertTrue(l.run(ask))
        assertEquals(1, requests.size)
        assertEquals("", l.content)
    }

    @Test fun brokenArgumentsDoNotPoisonHistory() {
        loop(listOf(listOf(call("{\"path\":\"cut")), listOf(say("ok")))).run(ask)
        val fn = (requests[1][1].arr("tool_calls")!![0] as JsonObject).obj("function")!!
        assertEquals("{}", fn.str("arguments"))
    }

    @Test fun stepLimitAsksForSummaryWithoutTools() {
        val l = loop(listOf(listOf(call()), listOf(call("{\"n\":1}")), listOf(say("summary"))), steps = 2)
        assertTrue(l.run(ask))
        assertEquals("summary", l.content)
        assertNull(toolSets.last())
    }

    @Test fun contextGuard() {
        assertThrows(LlmException::class.java) { loop(listOf(listOf(say("x"))), limit = 50).run(ask) }
        assertTrue(requests.isEmpty())
    }

    @Test fun stopDuringToolKeepsTheRound() {
        val cancel = Cancellation()
        val l = loop(listOf(listOf(call())), listOf(tool("t") { cancel.cancel(); "half" }), cancel = cancel)
        assertFalse(l.run(ask))
        assertEquals("half", rounds.single().single().result)
    }
}

class LlmClientTest {
    private fun serve(status: Int = 200, body: String, hold: Boolean = false, block: (String, () -> String?) -> Unit) {
        var auth: String? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val pool = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        server.executor = pool
        server.createContext("/") { x ->
            auth = x.requestHeaders.getFirst("Authorization")
            x.requestBody.readBytes()
            x.sendResponseHeaders(status, 0)
            x.responseBody.write(body.toByteArray())
            x.responseBody.flush()
            if (hold) Thread.sleep(10_000)
            x.close()
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}/v1") { auth }
        } finally {
            server.stop(0)
            pool.shutdownNow()
        }
    }

    private fun events(url: String, cancel: Cancellation = Cancellation()): List<StreamEvent> {
        val out = ArrayList<StreamEvent>()
        LlmClient(url, "secret").chatModel("m", 0.5, 100).stream(listOf(AgentLoop.message("user", "hi")), null, cancel) { out += it }
        return out
    }

    @Test fun streamsTextAndFragmentedCalls() = serve(body = """
        data: {"model":"m","choices":[{"delta":{"reasoning_content":"think"}}]}

        data: {"choices":[{"delta":{"content":"Привет"}}]}

        data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"a","function":{"name":"fs_read","arguments":"{\"pa"}}]}}]}

        data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"th\":\"x\"}"}}]},"finish_reason":"tool_calls"}]}

        data: {"choices":[],"usage":{"prompt_tokens":7,"completion_tokens":3}}

        data: [DONE]

    """.trimIndent()) { url, auth ->
        assertEquals(
            listOf(StreamEvent.Reasoning("think"), StreamEvent.Content("Привет"), StreamEvent.Usage(7, 3),
                StreamEvent.ToolCalls(listOf(ToolCall("a", "fs_read", "{\"path\":\"x\"}")))), events(url))
        assertEquals("Bearer secret", auth())
    }

    @Test fun errorsAreReadable() {
        serve(401, "{}") { url, _ -> assertTrue(assertThrows(LlmException::class.java) { events(url) }.message!!.contains("key")) }
        serve(524, "<html>") { url, _ -> assertTrue(assertThrows(LlmException::class.java) { events(url) }.message!!.contains("tunnel")) }
        serve(400, """{"error":{"message":"no model"}}""") { url, _ -> assertTrue(assertThrows(LlmException::class.java) { events(url) }.message!!.contains("no model")) }
        serve(body = "data: {\"choices\":[{\"delta\":{\"content\":\"half\"}}]}\n\n") { url, _ ->
            assertTrue(assertThrows(LlmException::class.java) { events(url) }.message!!.contains("before the reply was finished"))
        }
    }

    @Test fun stopBreaksASilentStream() = serve(body = "data: {\"choices\":[{\"delta\":{\"content\":\"a\"}}]}\n\n", hold = true) { url, _ ->
        val cancel = Cancellation()
        thread { Thread.sleep(500); cancel.cancel() }
        val start = System.nanoTime()
        events(url, cancel)
        assertTrue((System.nanoTime() - start) / 1_000_000 < 4000)
    }

    @Test fun models() = serve(body = """{"data":[{"id":"b","state":"loaded","loaded_context_length":8192},{"id":"a"}]}""") { url, _ ->
        assertEquals(listOf("a", "b"), LlmClient(url, "").listModels())
        assertEquals(8192, LlmClient(url, "").modelInfo("b").contextLimit)
        assertNull(LlmClient(url, "").modelInfo("b").seesImages)
    }
}

class FilesTest {
    @get:Rule val temp = TemporaryFolder()

    private val home by lazy { temp.newFolder("data", "workspace") }
    private val files by lazy { FileTools(home, listOf(home.parentFile)) }

    @Test fun writeReadReplace() {
        files.write("a/b.txt", "```\none\ntwo\n```", overwrite = false, append = false)
        assertEquals("one\ntwo\n", File(home, "a/b.txt").readText())
        assertThrows(ToolError::class.java) { files.write("a/b.txt", "x", overwrite = false, append = false) }
        files.write("a/b.txt", "three", overwrite = false, append = true)
        files.replace("a/b.txt", "two", "2")
        assertEquals("one\n2\nthree\n", files.read("a/b.txt", 0))
        assertTrue(File(home, "a/b.txt.bak").exists())
        assertTrue(files.search("THREE", "", Cancellation()).contains("b.txt:3"))
        assertThrows(ToolError::class.java) { files.replace("a/b.txt", "e", "E") }
    }

    @Test fun keepsEncodingAndLineBreaks() {
        val f = File(home, "old.txt").apply { writeBytes("привет\r\nмир\r\n".toByteArray(charset("windows-1251"))) }
        files.replace("old.txt", "привет\nмир", "пока\nмир")
        assertEquals("пока\r\nмир\r\n", f.readText(charset("windows-1251")))
        assertThrows(ToolError::class.java) { files.replace("old.txt", "пока", "漢") }
        assertEquals("пока\r\nмир\r\n", f.readText(charset("windows-1251")))
    }

    @Test fun appDataIsClosed() {
        File(home.parentFile, "key.txt").writeText("secret")
        assertThrows(ToolError::class.java) { files.read("../key.txt", 0) }
        assertThrows(ToolError::class.java) { files.read(File(home.parentFile, "key.txt").path, 0) }
        assertThrows(ToolError::class.java) { files.list("..") }
    }

    @Test fun chatsSurviveSaving() {
        val store = ChatStore(temp.newFolder("chats"))
        val calls = AgentLoop.apiCalls(listOf(ToolCall("1", "t", "{}")))
        val chat = Chat("c1", "Title", 5, listOf(Row("user", "q"), Row("assistant", "", toolCalls = calls), Row("tool", "r", toolCallId = "1", toolName = "t"), Row("note", "n", attachments = listOf("/a b.txt"))))
        store.save(chat)
        assertEquals(chat, store.load("c1"))
        assertEquals(listOf("user", "assistant", "tool"), historyMessages(chat.rows).map { it.str("role") })
        assertEquals("a\n\nb", historyMessages(listOf(Row("user", "a"), Row("note", "x"), Row("user", "b"))).single().str("content"))
        val prompt = systemPrompt("", "/w", "Android 16", false, "- Claw: LM Studio на 1234")
        assertTrue(prompt.startsWith("# Роль\nТы — Красная Панда") && prompt.contains(HARNESS_RULES) && prompt.endsWith("- Claw: LM Studio на 1234"))
        assertTrue(prompt.contains("Рабочая папка: /w.") && prompt.contains("общую память телефона Сай не открывал"))
        assertTrue(systemPrompt("Ты кот.", "/w", "x", true).let { it.startsWith("Ты кот.") && it.contains(HARNESS_RULES) && "Красная Панда" !in it && it.endsWith("Пока пусто.") })
        val list = listOf(Connection("1", "Home \"x\"", "http://a/v1", "m"))
        assertEquals(list, decodeConnections(encodeConnections(list)))
        assertEquals(emptyList<Connection>(), decodeConnections(""))
    }
}

/** Needs a POSIX sh; on Windows the one from Git. */
class ShellTest {
    private val sh = listOf("/bin/sh", "C:/Program Files/Git/usr/bin/sh.exe", "C:/Program Files/Git/bin/sh.exe").firstOrNull { File(it).exists() }
    private val here = File(".").canonicalFile

    private fun jobs(wait: Long) = ShellJobs(sh!!, mapOf("SAI" to "yes"), {}, wait)

    @Test fun outputCodeAndQuoting() {
        assumeTrue(sh != null)
        // no double quotes or double spaces here: Java on Windows mangles quotes in process arguments, Android does not
        val out = jobs(10).run("echo 'a b' \$SAI; echo err >&2; exit 3", here, Cancellation())
        assertTrue(out, out.startsWith("[exit code 3;") && out.contains("a b yes\nerr"))
        assertThrows(ToolError::class.java) { jobs(1).output(9, 0) }
    }

    @Test fun longCommandGoesToBackground() {
        assumeTrue(sh != null)
        val jobs = jobs(1)
        val out = jobs.run("echo first; while :; do :; done", here, Cancellation())
        assertTrue(out, out.contains("still running") && out.contains("first"))
        assertTrue(jobs.stop(1).contains("stopped"))
        assertTrue(jobs.stop(1).contains("not running"))
    }
}
