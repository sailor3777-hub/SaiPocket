package io.saipocket.core

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/** Text of a Word file (.docx): headings as #, lists as -, table rows joined with |. */
object Docx {
    private const val MAX_XML_BYTES = 20_000_000 // unpacked; a small zip can hold gigabytes

    fun text(file: File): String {
        try {
            ZipFile(file).use { zip ->
                val body = xml(zip, "word/document.xml")?.getElementsByTag("w:body")?.first() ?: throw ToolError("this is not a Word document")
                val headings = headings(xml(zip, "word/styles.xml"))
                body.getElementsByTag("mc:Fallback").remove() // a second copy of text boxes for old programs
                return StringBuilder().also { blocks(body, headings, it) }.toString().trim()
                    .ifEmpty { throw ToolError("the Word document has no text") }
            }
        } catch (e: IOException) {
            throw ToolError("the Word document cannot be opened, it may be damaged or protected with a password")
        }
    }

    private fun xml(zip: ZipFile, name: String): Document? {
        val entry = zip.getEntry(name) ?: return null
        val bytes = zip.getInputStream(entry).use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (out.size() + n > MAX_XML_BYTES) throw ToolError("the Word document is too large")
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
        return Jsoup.parse(bytes.inputStream(), null, "", Parser.xmlParser())
    }

    /** Style id -> heading level. The ids are localized by Word ("1" in a Russian one), the names inside are not. */
    private fun headings(styles: Document?): Map<String, Int> = styles?.getElementsByTag("w:style").orEmpty().mapNotNull { s ->
        val name = s.children().firstOrNull { it.tagName() == "w:name" }?.attr("w:val").orEmpty().lowercase()
        val level = if (name == "title") 1 else Regex("heading ([1-9])").matchEntire(name)?.groupValues?.get(1)?.toInt()
        level?.let { s.attr("w:styleId") to it }
    }.toMap()

    private fun blocks(parent: Element, headings: Map<String, Int>, out: StringBuilder) {
        for (e in parent.children()) when (e.tagName()) {
            "w:p" -> {
                val text = runs(e).trim()
                if (text.isEmpty()) continue
                val style = e.children().firstOrNull { it.tagName() == "w:pPr" }
                val level = headings[style?.getElementsByTag("w:pStyle")?.first()?.attr("w:val")]
                val list = style?.children()?.any { it.tagName() == "w:numPr" } == true
                out.append(if (level != null) "\n" + "#".repeat(level) + " " else if (list) "- " else "").append(text).append('\n')
            }
            "w:tbl" -> {
                for (row in e.children().filter { it.tagName() == "w:tr" }) {
                    out.append(row.children().filter { it.tagName() == "w:tc" }.joinToString(" | ") { cell ->
                        cell.getElementsByTag("w:p").joinToString(" ") { runs(it).trim() }.replace('\n', ' ').trim()
                    }).append('\n')
                }
                out.append('\n')
            }
            "w:sdt", "w:sdtContent", "w:ins", "w:customXml" -> blocks(e, headings, out)
        }
    }

    private fun runs(paragraph: Element): String = buildString {
        for (e in paragraph.allElements) when (e.tagName()) {
            "w:t" -> append(e.wholeText())
            "w:tab" -> if (e.parent()?.tagName() == "w:r") append('\t') // elsewhere it only describes a tab stop
            "w:br", "w:cr" -> append('\n')
        }
    }
}
