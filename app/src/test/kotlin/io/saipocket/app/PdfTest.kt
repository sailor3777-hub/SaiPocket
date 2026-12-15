package io.saipocket.app

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import io.saipocket.core.FileTools
import io.saipocket.core.ToolError
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PdfTest {
    private val app = RuntimeEnvironment.getApplication()
    private val folder = File(app.cacheDir, "pdf").apply { mkdirs() }
    private val files = FileTools(folder, emptyList()) { Pdf.text(app, it) }
    private val font = listOf("C:/Windows/Fonts/arial.ttf", "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf").map(::File).firstOrNull { it.exists() }

    private fun pdf(name: String, pages: List<String>, password: String = "") = PDDocument().use { doc ->
        PDFBoxResourceLoader.init(app)
        val face = PDType0Font.load(doc, font!!.inputStream())
        for (text in pages) {
            val page = PDPage().also(doc::addPage)
            if (text.isNotEmpty()) PDPageContentStream(doc, page).use { s ->
                s.beginText()
                s.setFont(face, 12f)
                s.newLineAtOffset(50f, 700f)
                s.showText(text)
                s.endText()
            }
        }
        if (password.isNotEmpty()) doc.protect(StandardProtectionPolicy("owner", password, AccessPermission()))
        doc.save(File(folder, name))
    }

    @Test fun textScanAndPassword() {
        assumeTrue(font != null)
        pdf("a.pdf", listOf("Счёт № 15 на 300 €", "", "Third page"))
        val text = files.read("a.pdf", 0)
        assertTrue(text, text.contains("--- page 1 of 3 ---\nСчёт № 15 на 300 €") && text.contains("page 2 of 3 --- (no text)") && text.contains("Third page"))
        fun refusal(name: String) = assertThrows(ToolError::class.java) { files.read(name, 0) }.message!!
        pdf("scan.pdf", listOf(""))
        assertTrue(refusal("scan.pdf").contains("scan"))
        pdf("locked.pdf", listOf("secret"), "pw")
        assertTrue(refusal("locked.pdf"), refusal("locked.pdf").contains("password"))
        File(folder, "bad.pdf").writeText("hello")
        assertTrue(refusal("bad.pdf").contains("damaged"))
    }
}
