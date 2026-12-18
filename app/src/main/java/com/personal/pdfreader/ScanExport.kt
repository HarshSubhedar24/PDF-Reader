package com.personal.pdfreader

import android.content.Context
import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.state.RenderingMode
import com.tom_roush.pdfbox.util.Matrix
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlin.math.min
import kotlin.math.sqrt

internal enum class ScanLanguage(val label: String) {
    Latin("English / Latin script"), Devanagari("Hindi / Devanagari")
}

internal class ScanOcr(language: ScanLanguage) : AutoCloseable {
    private val recognizer = when (language) {
        ScanLanguage.Latin -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        ScanLanguage.Devanagari -> TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
    }

    fun lines(bitmap: Bitmap): List<ScanLine> {
        val result = Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0)))
        return result.textBlocks.flatMap { block -> block.lines.mapNotNull { line ->
            val bounds = line.boundingBox ?: return@mapNotNull null
            ScanLine(line.text, bounds.left.toFloat() / bitmap.width, bounds.top.toFloat() / bitmap.height,
                bounds.right.toFloat() / bitmap.width, bounds.bottom.toFloat() / bitmap.height, line.confidence)
        } }
    }

    override fun close() = recognizer.close()
}

internal fun readScanQr(file: File): String? {
    try {
        val bitmap = ScanImages.decode(file, 1800)
        try {
            val client = BarcodeScanning.getClient(BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE).build())
            try {
                return Tasks.await(client.process(InputImage.fromBitmap(bitmap, 0))).firstNotNullOfOrNull { it.rawValue }
            } finally { client.close() }
        } finally { bitmap.recycle() }
    } finally {
        file.delete()
    }
}

internal enum class ScanFormat(val suffix: String, val mime: String) {
    Pdf("pdf", "application/pdf"),
    Word("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
    Excel("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
    PowerPoint("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation")
}

internal data class ScanOutput(val file: File, val format: ScanFormat, val name: String)

internal object ScanExport {
    fun safeName(value: String): String = value.trim().replace(Regex("""[\\/\p{Cntrl}:*?"<>|]"""), "_")
        .take(100).ifBlank { "StillRead scan" }

    fun stage(context: Context, name: String, format: ScanFormat): ScanOutput {
        val root = File(context.cacheDir, "scan-share")
        root.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 7 * 86_400_000L }
            ?.forEach { old -> old.listFiles()?.forEach(File::delete); old.delete() }
        val directory = File(root, UUID.randomUUID().toString())
        check(directory.mkdirs()) { "Could not create an export. Check free space." }
        val filename = "${safeName(name.removeSuffix(".${format.suffix}"))}.${format.suffix}"
        return ScanOutput(File(directory, filename), format, filename)
    }

    fun renderLimit(): Int = min(6000,
        sqrt(Runtime.getRuntime().maxMemory() / 20.0).toInt()).coerceAtLeast(1800)

    fun visibleLines(page: ScanPage, lines: List<ScanLine> = page.text.orEmpty()): List<ScanLine> {
        val redactions = page.edit.marks.filter { it.kind == MarkKind.Redact }
        return lines.filter { line ->
            redactions.none {
                val xs = it.points.filterIndexed { i, _ -> i % 2 == 0 }
                val ys = it.points.filterIndexed { i, _ -> i % 2 == 1 }
                val margin = .003f
                line.left < xs.max() + margin && line.right > xs.min() - margin &&
                    line.top < ys.max() + margin && line.bottom > ys.min() - margin
            }
        }
    }

    suspend fun pdf(context: Context, draft: ScanDraft, store: ScanStore, output: ScanOutput,
        searchable: Boolean, quality: Int, password: String, progress: (String) -> Unit) {
        PDFBoxResourceLoader.init(context.applicationContext)
        val memory = MemoryUsageSetting.setupTempFileOnly().setTempDir(context.cacheDir)
        PDDocument(memory).use { document ->
            document.documentInformation.title = draft.name
            val fonts = HashMap<Boolean, PDType0Font>()
            fun font(devanagari: Boolean): PDType0Font = fonts.getOrPut(devanagari) {
                val name = if (devanagari) "NotoSansDevanagari" else "NotoSans"
                context.assets.open("scan-fonts/$name-Regular.ttf").use { PDType0Font.load(document, it) }
            }
            for ((index, source) in draft.pages.withIndex()) {
                coroutineContext.ensureActive()
                progress("Exporting page ${index + 1} of ${draft.pages.size}…")
                val bitmap = ScanImages.render(store.source(source), source.edit, renderLimit())
                try {
                    val size = when (source.edit.size) {
                        ScanSize.Original -> PDRectangle(bitmap.width * .36f, bitmap.height * .36f)
                        ScanSize.A4 -> PDRectangle.A4
                        ScanSize.Letter -> PDRectangle.LETTER
                    }
                    val box = if (source.edit.size != ScanSize.Original && bitmap.width > bitmap.height) {
                        PDRectangle(size.height, size.width)
                    } else size
                    val page = PDPage(box)
                    document.addPage(page)
                    val scale = min(box.width / bitmap.width, box.height / bitmap.height)
                    val width = bitmap.width * scale
                    val height = bitmap.height * scale
                    val left = (box.width - width) / 2
                    val bottom = (box.height - height) / 2
                    PDPageContentStream(document, page).use { stream ->
                        val image = if (source.edit.marks.any { it.kind == MarkKind.Redact }) {
                            LosslessFactory.createFromImage(document, bitmap)
                        } else JPEGFactory.createFromImage(document, bitmap, quality / 100f)
                        stream.drawImage(image, left, bottom, width, height)
                        if (searchable) {
                            stream.setRenderingMode(RenderingMode.NEITHER)
                            for (line in visibleLines(source).filter { it.value.isNotBlank() }) {
                                val value = line.value.replace(Regex("[\\p{Cc}\\p{Cf}]"), " ")
                                val runs = Regex("[\\u0900-\\u097F\\uA8E0-\\uA8FF]+|[^\\u0900-\\u097F\\uA8E0-\\uA8FF]+")
                                    .findAll(value).map { match ->
                                        font(match.value.first() in '\u0900'..'\u097f' ||
                                            match.value.first() in '\ua8e0'..'\ua8ff') to match.value
                                    }.toList()
                                val textSize = ((line.bottom - line.top) * height * .83f).coerceAtLeast(2f)
                                val textWidth = try { runs.sumOf { (face, run) ->
                                    face.getStringWidth(run).toDouble()
                                }.toFloat() * textSize / 1000f }
                                    catch (_: IllegalArgumentException) {
                                        throw IOException("Page ${index + 1} contains characters the PDF font cannot encode. Review its recognized text.")
                                    }
                                if (textWidth <= 0f) continue
                                val stretch = ((line.right - line.left) * width / textWidth).coerceIn(.1f, 10f)
                                stream.beginText()
                                stream.setTextMatrix(Matrix(stretch, 0f, 0f, 1f,
                                    left + line.left * width, bottom + (1 - line.bottom) * height))
                                runs.forEach { (face, run) ->
                                    stream.setFont(face, textSize)
                                    stream.showText(run)
                                }
                                stream.endText()
                            }
                        }
                    }
                } finally {
                    bitmap.recycle()
                }
            }
            coroutineContext.ensureActive()
            if (password.isNotEmpty()) {
                val policy = StandardProtectionPolicy(UUID.randomUUID().toString(), password, AccessPermission())
                policy.encryptionKeyLength = 256
                document.protect(policy)
            }
            document.save(output.file)
        }
        if (password.isEmpty()) PdfPageFiles.validate(context, output.file, draft.pages.size)
        else {
            try {
                PdfPageFiles.open(context, output.file).use { throw IOException("The PDF did not require a password.") }
            } catch (_: com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException) {
                PDDocument.load(output.file, password, memory).use {
                    check(it.numberOfPages == draft.pages.size) { "Password-protected PDF failed validation." }
                }
            }
        }
    }
}
