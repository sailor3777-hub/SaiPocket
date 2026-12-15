package io.saipocket.app

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.text.PDFTextStripper
import io.saipocket.core.ToolError
import java.io.File
import java.io.IOException

/** Text of a PDF, page by page. */
object Pdf {
    private const val MAX_CHARS = 2_000_000

    fun text(context: Context, file: File): String {
        PDFBoxResourceLoader.init(context.applicationContext)
        try {
            // the working data goes to a temporary file: a phone gives an app little memory
            PDDocument.load(file, MemoryUsageSetting.setupTempFileOnly().setTempDir(context.cacheDir)).use { pdf ->
                val pages = pdf.numberOfPages
                val stripper = PDFTextStripper()
                val out = StringBuilder()
                var empty = true
                for (page in 1..pages) {
                    stripper.startPage = page
                    stripper.endPage = page
                    val text = stripper.getText(pdf).trim()
                    if (text.isNotEmpty()) empty = false
                    out.append("--- page $page of $pages ---").append(if (text.isEmpty()) " (no text)\n" else "\n$text\n")
                    if (out.length > MAX_CHARS) {
                        out.append("[the rest of the document was left out]")
                        break
                    }
                }
                if (empty) throw ToolError("the PDF has no text layer (it looks like a scan). The user can send its pages as pictures instead")
                return out.toString()
            }
        } catch (e: InvalidPasswordException) {
            throw ToolError("the PDF is protected with a password")
        } catch (e: IOException) {
            throw ToolError("the PDF cannot be opened, it may be damaged: ${e.message}")
        }
    }
}
