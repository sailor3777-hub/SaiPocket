package io.saipocket.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.JsonObject
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder

class WebTest {
    private val cancel = Cancellation()

    private fun serve(handler: (HttpExchange) -> Triple<Int, String, String>, block: (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { x ->
            val (code, type, body) = handler(x)
            if (code in 300..399) x.responseHeaders.add("Location", body) else x.responseHeaders.add("Content-Type", type)
            val bytes = body.toByteArray()
            x.sendResponseHeaders(code, bytes.size.toLong())
            x.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }

    private fun refusal(block: () -> Unit) = assertThrows(ToolError::class.java) { block() }.message!!

    @Test fun searchSendsTheTokenAndReadsHits() = serve({ x ->
        assertEquals("id", x.requestHeaders.getFirst("CF-Access-Client-Id"))
        assertEquals("pw", x.requestHeaders.getFirst("CF-Access-Client-Secret"))
        assertTrue(URLDecoder.decode(x.requestURI.rawQuery, "UTF-8").contains("q=погода & ветер"))
        Triple(200, "application/json", """{"results":[{"title":"A\n b","url":"https://a.example/x","content":"text"},{"title":"bad","url":"javascript:1"}]}""")
    }) { url ->
        val hit = Searx(url, "id", "pw").search("погода & ветер", "general").single()
        assertEquals("A b", hit.title)
    }

    @Test fun searchProblemsAreExplained() {
        serve({ Triple(403, "text/html", "") }) { assertTrue(refusal { Searx(it).search("q", "general") }.contains("search.formats")) }
        serve({ Triple(302, "", "https://login.example/") }) { assertTrue(refusal { Searx(it).search("q", "general") }.contains("login")) }
        serve({ Triple(200, "text/html", "<html>") }) { assertTrue(refusal { Searx(it).search("q", "general") }.contains("JSON")) }
        assertTrue(refusal { Searx("http://x").search("q", "pictures") }.contains("category"))
    }

    @Test fun pageBecomesText() {
        val html = """<html><head><title>T</title><style>x{}</style></head><body><nav>menu</nav><h1>Head</h1><p>One
            <b>two</b></p><ul><li>item</li><li></li></ul><pre>a
  b</pre><table><tr><td>1</td><td>2</td></tr></table><script>bad()</script><a href="/next#x">next</a></body></html>"""
        assertEquals("# Head\n\nOne two\n\n- item\n\na\n  b\n\n1 | 2 |\n\nnext", PageReader.htmlText(Jsoup.parse(html)))
        serve({ Triple(200, "text/html; charset=utf-8", html) }) { url ->
            val text = PageReader(allowPrivate = true).read("$url/page", 0, cancel)
            assertTrue(text, text.contains("Title: T") && text.contains("$url/next") && !text.contains("bad()") && !text.contains("menu"))
        }
        serve({ Triple(200, "image/png", "x") }) { url -> assertTrue(refusal { PageReader(true).read(url, 0, cancel) }.contains("not a text page")) }
    }

    @Test fun homeNetworkIsClosed() {
        var reached = false
        serve({ reached = true; Triple(200, "text/plain", "secret") }) { url ->
            assertTrue(refusal { PageReader().read(url, 0, cancel) }.contains("private"))
        }
        assertFalse(reached)
        fun public(ip: String) = PageReader.isPublic(InetAddress.getByName(ip))
        for (ip in listOf("127.0.0.1", "10.0.0.1", "192.168.137.1", "172.20.0.1", "169.254.1.1", "100.64.0.1", "0.0.0.0", "::1", "fe80::1", "fd00::1", "::ffff:192.168.1.1")) assertFalse(ip, public(ip))
        for (ip in listOf("1.1.1.1", "160.79.104.10", "2606:4700::1111")) assertTrue(ip, public(ip))
    }

    @Test fun onlyMadeUpAddressesAsk() = serve({ x ->
        if (x.requestURI.path == "/search") Triple(200, "application/json", """{"results":[{"title":"t","url":"http://${x.requestHeaders.getFirst("Host")}/found"}]}""")
        else Triple(200, "text/plain", "page")
    }) { url ->
        var asked = 0
        val history = listOf(Row("user", "look at $url/mine."), Row("assistant", "$url/assistant"), Row("tool", "$url/file", toolName = "fs_read"))
        val router = ToolRouter(WebTools(Searx(url), history, PageReader(allowPrivate = true)).tools()) { _, _ -> asked++; false }
        fun read(path: String) = router.handle("web_read", "{\"url\":\"$url$path\"}", cancel)
        assertTrue(read("/mine").contains("page"))
        assertTrue(read("/found").contains("declined"))
        router.handle("web_search", """{"query":"x"}""", cancel)
        assertTrue(read("/found").contains("page"))
        assertEquals(1, asked)
        for (path in listOf("/assistant", "/file", "/mine?data=secret")) assertTrue(read(path).contains("declined"))
        assertEquals(4, asked)
    }

    @Test fun withoutAnAddressThereIsNoSearch() = assertEquals(listOf("web_read"), WebTools(null, emptyList()).tools().map { it.name })

    @Test fun searchAddresses() {
        assertEquals("https://search.example.com", ServerUrl.site("search.example.com"))
        assertEquals("http://192.168.1.5:8080", ServerUrl.site("192.168.1.5:8080/"))
        assertEquals("https://example.com/searxng", ServerUrl.site("https://example.com/searxng/search?q=1"))
    }
}

class AttachmentsTest {
    private fun JsonObject.parts() = arr("content")!!.map { it as JsonObject }
    private fun picture(name: String) = Row("user", name, attachments = listOf("/w/$name.jpg"))

    @Test fun onlyRecentPicturesAreSent() {
        val rows = listOf(picture("a"), Row("assistant", "1"), picture("b"), Row("assistant", "2"), picture("c"))
        val sent = historyMessages(rows) { "data:$it" }
        assertTrue(sent[0].str("content")!!.contains("not shown again"))
        assertEquals("data:/w/b.jpg", sent[2].parts()[1].obj("image_url")!!.str("url"))
        assertEquals("data:/w/c.jpg", sent[4].parts()[1].obj("image_url")!!.str("url"))
        assertTrue(estimateRequestTokens(sent, null) in 2400..2700)
    }

    @Test fun filesAndBlindModels() {
        val rows = listOf(Row("user", "", attachments = listOf("/w/notes.txt")), Row("note", "x"), picture("p"))
        val text = historyMessages(rows, seesImages = false) { "data:" }.single().str("content")!!
        assertTrue(text, text.startsWith("p\n[Attached file") && text.contains("cannot see pictures"))
    }
}
