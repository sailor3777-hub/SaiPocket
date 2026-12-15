package io.saipocket.core

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class WeatherTest {
    private val queries = ArrayList<String>()

    private fun weather(geocode: (String) -> String, block: (Weather) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { x ->
            val query = URLDecoder.decode(x.requestURI.rawQuery, "UTF-8")
            queries += query
            val body = if (x.requestURI.path == "/geo") geocode(query) else """{"timezone":"Europe/Berlin",
                "current":{"time":"2026-12-14T12:00","temperature_2m":-1.5,"apparent_temperature":-6,"relative_humidity_2m":80,"precipitation":0,"weather_code":71,"wind_speed_10m":4.2,"wind_direction_10m":350,"wind_gusts_10m":9},
                "daily":{"time":["2026-12-14","2026-12-15"],"weather_code":[71,3],"temperature_2m_max":[1,2.5],"temperature_2m_min":[-4,-1],"precipitation_sum":[2.1,0],"precipitation_probability_max":[70,null],"wind_speed_10m_max":[8,5]}}"""
            val bytes = body.toByteArray()
            x.sendResponseHeaders(200, bytes.size.toLong())
            x.responseBody.use { it.write(bytes) }
        }
        server.start()
        val base = "http://127.0.0.1:${server.address.port}"
        try {
            block(Weather("$base/geo", "$base/forecast"))
        } finally {
            server.stop(0)
        }
    }

    private val paris = """{"results":[{"name":"Paris","country":"France","latitude":48.85,"longitude":2.35},{"name":"Paris","admin1":"Texas","country":"United States","latitude":33.66,"longitude":-95.55}]}"""

    @Test fun reportAndCountry() = weather({ paris }) { w ->
        val text = w.report("Paris, united states", 2, Cancellation())
        assertTrue(text, text.startsWith("Weather for Paris, Texas, United States (33.66, -95.55), time zone Europe/Berlin"))
        assertTrue(text, text.contains("light snow, -1.5 °C (feels like -6 °C), humidity 80%, wind 4.2 m/s from N"))
        assertTrue(text, text.contains("2026-12-14: light snow, -4..1 °C, precipitation 2.1 mm (70% chance), wind up to 8 m/s"))
        assertTrue(text, text.contains("2026-12-15: overcast, -1..2.5 °C, precipitation 0 mm, wind up to 5 m/s"))
        assertTrue(queries.last().contains("forecast_days=2"))
    }

    @Test fun russianNamesFallBackToEnglish() = weather({ if ("language=ru" in it) "{}" else paris }) { w ->
        assertTrue(w.report("Париж", 99, Cancellation()).contains("France"))
        assertTrue(queries[0].contains("language=ru") && queries[1].contains("language=en") && queries[2].contains("forecast_days=16"))
    }

    /** Against the real service, only when asked: SAI_LIVE=1. */
    @Test fun live() {
        org.junit.Assume.assumeTrue(System.getenv("SAI_LIVE") == "1")
        val text = Weather().report("Москва, Россия", 2, Cancellation())
        println(text)
        assertTrue(text, text.contains("Now (") && !text.contains("?"))
    }

    @Test fun coordinatesAndRefusals() = weather({ "{}" }) { w ->
        assertTrue(w.report("55.75, 37.62", 1, Cancellation()).contains("55.75, 37.62"))
        assertEquals(1, queries.size)
        for (bad in listOf("95, 10", "", "Nowhere")) assertThrows(ToolError::class.java) { w.report(bad, 1, Cancellation()) }
    }
}

class DocxTest {
    @get:Rule val temp = TemporaryFolder()

    private fun docx(name: String, body: String): File = File(temp.root, name).also { f ->
        val ns = "xmlns:w=\"w\" xmlns:mc=\"mc\""
        ZipOutputStream(f.outputStream()).use { zip ->
            fun add(path: String, text: String) { zip.putNextEntry(ZipEntry(path)); zip.write(text.toByteArray()); zip.closeEntry() }
            add("word/styles.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?><w:styles $ns><w:style w:styleId=\"2\"><w:name w:val=\"heading 2\"/></w:style></w:styles>")
            add("word/document.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?><w:document $ns><w:body>$body</w:body></w:document>")
        }
    }

    @Test fun structureIsKept() {
        docx("a.docx", """<w:p><w:pPr><w:pStyle w:val="2"/><w:tabs><w:tab w:val="left"/></w:tabs></w:pPr><w:r><w:t>Глава</w:t></w:r></w:p>
            <w:p><w:r><w:t xml:space="preserve">Один </w:t></w:r><w:r><w:t>два</w:t><w:tab/><w:t>&lt;3&gt;</w:t></w:r><w:del><w:r><w:delText>gone</w:delText></w:r></w:del></w:p>
            <w:p><w:pPr><w:numPr/></w:pPr><w:r><w:t>пункт</w:t></w:r></w:p>
            <w:sdt><w:sdtContent><w:p><w:r><w:t>поле</w:t></w:r></w:p></w:sdtContent></w:sdt>
            <w:tbl><w:tr><w:tc><w:p><w:r><w:t>a</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>b</w:t></w:r></w:p></w:tc></w:tr></w:tbl>
            <w:p><mc:AlternateContent><mc:Choice><w:r><w:t>box</w:t></w:r></mc:Choice><mc:Fallback><w:r><w:t>box</w:t></w:r></mc:Fallback></mc:AlternateContent></w:p>""")
        val files = FileTools(temp.root, emptyList())
        assertEquals("## Глава\nОдин два\t<3>\n- пункт\nполе\na | b\n\nbox", files.read("a.docx", 0))
        assertTrue(files.read("a.docx", 9).startsWith("Один"))
    }

    @Test fun documentsAreReadOnly() {
        val file = docx("a.docx", "<w:p><w:r><w:t>x</w:t></w:r></w:p>")
        val before = file.readBytes()
        val files = FileTools(temp.root, emptyList())
        assertThrows(ToolError::class.java) { files.write("a.docx", "text", overwrite = true, append = false) }
        assertThrows(ToolError::class.java) { files.replace("a.docx", "x", "y") }
        assertTrue(before.contentEquals(file.readBytes()))
        File(temp.root, "bad.docx").writeText("not a zip")
        assertTrue(assertThrows(ToolError::class.java) { files.read("bad.docx", 0) }.message!!.contains("damaged"))
        assertFalse(isDocument("a.doc"))
    }
}