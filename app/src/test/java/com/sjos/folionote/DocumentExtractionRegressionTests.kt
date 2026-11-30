package com.sjos.folionote

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.sjos.folionote.data.local.SourceStatus
import com.sjos.folionote.data.local.SourceType
import com.sjos.folionote.engine.document.DocumentExtractor
import com.sjos.folionote.engine.document.ExtractedPage
import com.sjos.folionote.engine.document.MAX_ZIP_ENTRY_BYTES
import com.sjos.folionote.engine.document.OcrEngine
import com.sjos.folionote.engine.document.OcrExtractionSummary
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class DocumentExtractionRegressionTests {
    @get:Rule
    val temp = TemporaryFolder()

    @Before
    fun initializePdfBox() {
        PDFBoxResourceLoader.init(ApplicationProvider.getApplicationContext<Application>())
    }

    private class RecordingOcrEngine(
        private val result: Result<OcrExtractionSummary>
    ) : OcrEngine {
        var calls = 0

        override suspend fun extractText(file: File): Result<List<ExtractedPage>> =
            error("Expected OCR report")

        override suspend fun extractTextWithReport(file: File, sourceType: SourceType): Result<OcrExtractionSummary> {
            assertEquals(SourceType.PDF, sourceType)
            calls++
            return result
        }
    }

    /** Registra quais páginas o extrator pediu ao OCR (o caso de uma página vazia em PDF grande). */
    private class PageRecordingOcrEngine : OcrEngine {
        var requestedPages: Set<Int>? = null

        override suspend fun extractText(file: File): Result<List<ExtractedPage>> =
            error("Expected page-selective OCR")

        override suspend fun extractTextWithReport(
            file: File,
            sourceType: SourceType,
            pageNumbers: Set<Int>?
        ): Result<OcrExtractionSummary> {
            requestedPages = pageNumbers
            val pages = (pageNumbers ?: emptySet()).map { ExtractedPage(it, "ocr $it") }
            return Result.success(OcrExtractionSummary(pages = pages, providerUsed = "Test OCR"))
        }
    }

    private fun pdf(vararg texts: String): File {
        val file = temp.newFile("document.pdf")
        PDDocument().use { document ->
            document.documentInformation.title = "Mixed document"
            document.documentInformation.author = "Test author"
            texts.forEach { text ->
                val page = PDPage()
                document.addPage(page)
                if (text.isNotEmpty()) {
                    PDPageContentStream(document, page).use { content ->
                        content.beginText()
                        content.setFont(PDType1Font.HELVETICA, 12f)
                        content.newLineAtOffset(40f, 700f)
                        content.showText(text)
                        content.endText()
                    }
                }
            }
            document.save(file)
        }
        return file
    }

    @Test
    fun onlyPagesWithoutSelectableTextAreSentToOcr() = runTest {
        val engine = PageRecordingOcrEngine()
        val result = DocumentExtractor(ocrEngine = engine).extract(
            pdf(
                "Texto selecionável da primeira página com conteúdo suficiente",
                "",
                "Texto selecionável da terceira página com conteúdo suficiente",
                "Quarta página também com texto suficiente para indexar"
            ),
            SourceType.PDF
        )
        assertEquals(setOf(2), engine.requestedPages)
        assertEquals("ocr 2", result.pages.first { it.pageNumber == 2 }.text)
        assertTrue(result.pages.first { it.pageNumber == 1 }.text.startsWith("Texto selecionável"))
        assertFalse(result.requiresOcr)
    }

    @Test
    fun mixedPdfMergesOcrByOriginalPageNumberWithoutReplacingSelectableText() = runTest {
        val first = "Selectable text on the first page"
        val third = "Selectable text on the third page"
        val engine = RecordingOcrEngine(Result.success(OcrExtractionSummary(
            pages = listOf(
                ExtractedPage(4, "Scanned fourth page"),
                ExtractedPage(1, "Incorrect OCR of native text"),
                ExtractedPage(2, "Scanned second page")
            ),
            failedPages = mapOf(3 to "Irrelevant OCR failure on a native page"),
            providerUsed = "Test OCR"
        )))

        val result = DocumentExtractor(ocrEngine = engine).extract(pdf(first, "", third, ""), SourceType.PDF)

        assertEquals(1, engine.calls)
        assertEquals(listOf(1, 2, 3, 4), result.pages.map { it.pageNumber })
        assertEquals(listOf(first, "Scanned second page", third, "Scanned fourth page"), result.pages.map { it.text })
        assertEquals("[Página 1]\n$first\n\n[Página 2]\nScanned second page\n\n[Página 3]\n$third\n\n[Página 4]\nScanned fourth page", result.fullText)
        assertEquals("4", result.metadata["pages"])
        assertEquals("Mixed document", result.metadata["pdf_title"])
        assertEquals("Test author", result.metadata["pdf_author"])
        assertEquals("Test OCR", result.metadata["ocr_provider"])
        assertNull(result.metadata["ocr_failed_pages"])
        assertNull(result.statusOverride)
        assertFalse(result.requiresOcr)
    }

    @Test
    fun partialOcrKeepsNativeTextAndReportsFailedAndMissingPages() = runTest {
        val native = "This page has selectable text"
        val engine = RecordingOcrEngine(Result.success(OcrExtractionSummary(
            pages = listOf(ExtractedPage(2, ""), ExtractedPage(3, "Recognized third page")),
            failedPages = mapOf(2 to "OCR failed"),
            providerUsed = "Test OCR"
        )))

        val result = DocumentExtractor(ocrEngine = engine).extract(pdf(native, "7", "", ""), SourceType.PDF)

        assertEquals(listOf(native, "7", "Recognized third page", ""), result.pages.map { it.text })
        assertEquals("4", result.metadata["pages"])
        assertEquals("2,4", result.metadata["ocr_failed_pages"])
        assertEquals(SourceStatus.PARTIAL, result.statusOverride)
        assertTrue(result.partialError.orEmpty().contains("2, 4"))
        assertFalse(result.requiresOcr)
    }

    @Test
    fun totalOcrFailureStillAllowsIndexingSelectablePages() = runTest {
        val native = "This text must remain available for indexing"
        val engine = RecordingOcrEngine(Result.failure(IOException("OCR unavailable")))

        val result = DocumentExtractor(ocrEngine = engine).extract(pdf(native, ""), SourceType.PDF)

        assertEquals("[Página 1]\n$native", result.fullText)
        assertEquals(2, result.pages.size)
        assertFalse(result.requiresOcr)
        assertEquals(SourceStatus.PARTIAL, result.statusOverride)
        assertEquals("OCR unavailable", result.partialError)
        assertEquals("true", result.metadata["ocr_needed"])
        assertEquals("2", result.metadata["ocr_failed_pages"])
    }

    @Test
    fun fullyScannedPdfStillRequiresOcrWhenEngineFails() = runTest {
        val engine = RecordingOcrEngine(Result.failure(IOException("OCR unavailable")))
        val result = DocumentExtractor(ocrEngine = engine).extract(pdf("", ""), SourceType.PDF)

        assertTrue(result.requiresOcr)
        assertEquals("", result.fullText)
        assertEquals(2, result.pages.size)
    }

    @Test
    fun fullySelectablePdfDoesNotInvokeOcrAtTheFifteenCharacterBoundary() = runTest {
        val engine = RecordingOcrEngine(Result.failure(IOException("Must not be called")))
        val result = DocumentExtractor(ocrEngine = engine)
            .extract(pdf("123456789012345", "Another selectable page"), SourceType.PDF)

        assertEquals(0, engine.calls)
        assertFalse(result.requiresOcr)
        assertNull(result.metadata["ocr"])
        assertEquals(2, result.pages.size)
    }

    @Test
    fun ocrThresholdIsPerPageAndIgnoresWhitespace() = runTest {
        val engine = RecordingOcrEngine(Result.success(OcrExtractionSummary(
            pages = listOf(ExtractedPage(2, "Second scan"), ExtractedPage(1, "First scan"))
        )))
        val result = DocumentExtractor(ocrEngine = engine)
            .extract(pdf("12345 67890", "abcde fghij"), SourceType.PDF)

        assertEquals(1, engine.calls)
        assertEquals(listOf("First scan", "Second scan"), result.pages.map { it.text })
    }

    private fun docx(writeXml: (ZipOutputStream) -> Unit): File {
        val file = temp.newFile("document.docx")
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("word/document.xml"))
            writeXml(zip)
            zip.closeEntry()
        }
        return file
    }

    @Test
    fun normalDocxStillExtractsUnicodeHeadingsAndTables() = runTest {
        val file = docx { zip ->
            zip.write("""
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body>
                    <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>Introdução</w:t></w:r></w:p>
                    <w:tbl><w:tr>
                      <w:tc><w:p><w:r><w:t>Ação</w:t></w:r></w:p></w:tc>
                      <w:tc><w:p><w:r><w:t>São Paulo</w:t></w:r></w:p></w:tc>
                    </w:tr></w:tbl>
                  </w:body>
                </w:document>
            """.trimIndent().toByteArray(Charsets.UTF_8))
        }
        val result = DocumentExtractor().extract(file, SourceType.DOCX)
        assertTrue(result.fullText.contains("# Introdução"))
        assertTrue(result.fullText.contains("| Ação | São Paulo |"))
    }

    @Test
    fun docxMainXmlExactlyAtTheLimitStillParses() = runTest {
        val file = docx { zip ->
            val prefix = """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>Dentro do limite</w:t></w:r></w:p>""".toByteArray()
            val suffix = "</w:body></w:document>".toByteArray()
            zip.write(prefix)
            var remaining = MAX_ZIP_ENTRY_BYTES - prefix.size - suffix.size
            val comment = ("<!--" + "x".repeat(8185) + "-->").toByteArray()
            while (remaining >= comment.size) {
                zip.write(comment)
                remaining -= comment.size
            }
            zip.write(ByteArray(remaining.toInt()) { 32 })
            zip.write(suffix)
        }
        val result = DocumentExtractor().extract(file, SourceType.DOCX)
        assertEquals("Dentro do limite", result.fullText)
    }

    @Test
    fun docxMainXmlIsLimitedByDecompressedBytesNotCompressedSizeOrCharacterCount() = runTest {
        val file = docx { zip ->
            zip.write("""<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>""".toByteArray())
            // One large XML text node: UTF-8 uses two bytes per character. Write in chunks so
            // the fixture itself never allocates the full decompressed entry in memory.
            val chunk = "é".repeat(4096).toByteArray(Charsets.UTF_8)
            repeat((MAX_ZIP_ENTRY_BYTES / chunk.size).toInt()) { zip.write(chunk) }
            zip.write("</w:t></w:r></w:p></w:body></w:document>".toByteArray())
        }
        assertTrue(file.length() < 128 * 1024)
        try {
            DocumentExtractor().extract(file, SourceType.DOCX)
            fail("Expected the decompressed XML size limit to reject this DOCX")
        } catch (error: IOException) {
            assertTrue(error.message.orEmpty().contains("grande demais"))
            assertTrue(error.message.orEmpty().contains("16 MB"))
        }
    }
}
