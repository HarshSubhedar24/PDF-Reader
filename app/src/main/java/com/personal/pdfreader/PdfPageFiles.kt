package com.personal.pdfreader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDColor
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceRGB
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationMarkup
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationText
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import java.io.IOException

internal data class PageChange(
    val id: Int,
    val sourceIndex: Int?,
    val rotation: Int = 0,
    val markups: List<PageMarkup> = emptyList()
)

internal data class PageMarkup(
    val text: String,
    val isNote: Boolean,
    val corner: Int,
    val color: Int,
    val textSize: Int,
    val opacity: Float
)

internal object PdfPageFiles {
    private fun memory(context: Context) =
        MemoryUsageSetting.setupTempFileOnly().setTempDir(context.cacheDir)

    fun open(context: Context, file: File): PDDocument {
        PDFBoxResourceLoader.init(context.applicationContext)
        return PDDocument.load(file, memory(context))
    }

    fun validate(context: Context, file: File, expectedPages: Int? = null) {
        open(context, file).use {
            if (it.numberOfPages < 1 || expectedPages != null && expectedPages != it.numberOfPages) {
                throw IOException("PDF page count does not match")
            }
        }
    }

    fun copyFrom(context: Context, uri: Uri): File {
        val file = File.createTempFile("stillread-source-", ".pdf", context.cacheDir)
        try {
            val source = context.contentResolver.openInputStream(uri) ?: throw IOException("PDF unavailable")
            source.use { input -> file.outputStream().use { input.copyTo(it) } }
            return file
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    fun thumbnail(file: File, page: PageChange): Bitmap? {
        val index = page.sourceIndex ?: return null
        val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = try {
            PdfRenderer(descriptor)
        } catch (e: Exception) {
            descriptor.close()
            throw e
        }
        return renderer.use {
            it.openPage(index).use { source ->
                val scale = 144f / maxOf(source.width, source.height)
                Bitmap.createBitmap(
                    (source.width * scale).toInt().coerceAtLeast(1),
                    (source.height * scale).toInt().coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888
                ).apply {
                    eraseColor(android.graphics.Color.WHITE)
                    source.render(this, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                }
            }
        }
    }

    fun create(
        context: Context,
        source: File,
        pages: List<PageChange>,
        extract: Boolean,
        append: List<Uri> = emptyList()
    ): File {
        require(pages.isNotEmpty())
        val output = File.createTempFile("stillread-pages-", ".pdf", context.cacheDir)
        try {
            val expectedPages = open(context, source).use { original ->
                if (original.isEncrypted) throw IOException("Page operations require an unencrypted PDF")
                if (extract) {
                    PDDocument(memory(context)).use { selected ->
                        pages.forEach { change ->
                            val page = change.sourceIndex?.let { original.getPage(it) }
                            val target = if (page == null) {
                                blankPage(change).also(selected::addPage)
                            } else {
                                selected.importPage(page).apply {
                                    resources = page.resources
                                    annotations = annotations.toMutableList()
                                    rotation = (page.rotation + change.rotation) % 360
                                }
                            }
                            addMarkups(selected, target, change.markups)
                        }
                        selected.save(output)
                        selected.numberOfPages
                    }
                } else {
                    rearrange(original, pages)
                    val merger = PDFMergerUtility()
                    append.forEach { uri ->
                        val addition = copyFrom(context, uri)
                        try {
                            open(context, addition).use {
                                if (it.isEncrypted) throw IOException("Encrypted PDF cannot be merged")
                                merger.appendDocument(original, it)
                            }
                        } finally {
                            addition.delete()
                        }
                    }
                    original.save(output)
                    original.numberOfPages
                }
            }
            validate(context, output, expectedPages)
            return output
        } catch (e: Exception) {
            output.delete()
            throw e
        }
    }

    private fun blankPage(change: PageChange): PDPage =
        PDPage(PDRectangle.A4).apply { rotation = change.rotation }

    private fun rearrange(document: PDDocument, changes: List<PageChange>) {
        // Retain the original page dictionaries so links and outline entries still identify
        // the same surviving pages after their positions change.
        val original = document.pages.toList()
        val pages = changes.map { change ->
            change.sourceIndex?.let { index ->
                original[index].apply {
                    mediaBox = mediaBox
                    cropBox = cropBox
                    resources = resources
                    rotation = (rotation + change.rotation) % 360
                }
            } ?: blankPage(change)
        }
        val retained = pages.map { it.cosObject }.toSet()
        pruneBookmarks(document, retained)
        original.forEach(document::removePage)
        pages.forEach(document::addPage)
        pages.zip(changes).forEach { (page, change) -> addMarkups(document, page, change.markups) }
    }

    fun textBoxCanEncode(text: String): Boolean = runCatching {
        PDType1Font.HELVETICA.encode(text)
    }.isSuccess

    private fun addMarkups(document: PDDocument, page: PDPage, markups: List<PageMarkup>) {
        val box = page.cropBox
        markups.forEach { markup ->
            val width = minOf(if (markup.isNote) 24f else 220f, box.width * .85f)
            val height = minOf(if (markup.isNote) 24f else 84f, box.height * .85f)
            val inset = minOf(18f, minOf(box.width, box.height) * .05f)
            val left = if (markup.corner % 2 == 0) box.lowerLeftX + inset
                else box.upperRightX - width - inset
            val bottom = if (markup.corner < 2) box.upperRightY - height - inset
                else box.lowerLeftY + inset
            val color = when (markup.color) {
                1 -> floatArrayOf(0f, 0f, 0f)
                2 -> floatArrayOf(.72f, .14f, .17f)
                else -> floatArrayOf(.09f, .34f, .25f)
            }
            val annotation = if (markup.isNote) {
                PDAnnotationText().apply {
                    name = PDAnnotationText.NAME_NOTE
                    this.color = PDColor(color, PDDeviceRGB.INSTANCE)
                }
            } else {
                PDAnnotationMarkup(COSDictionary().apply {
                    setName(COSName.SUBTYPE, PDAnnotationMarkup.SUB_TYPE_FREETEXT)
                }).apply {
                    setDefaultAppearance("/Helv " + markup.textSize + " Tf " + color.joinToString(" ") + " rg")
                }
            }
            annotation.rectangle = PDRectangle(left, bottom, width, height)
            annotation.contents = markup.text
            annotation.constantOpacity = markup.opacity
            annotation.isPrinted = true
            annotation.setPage(page)
            annotation.constructAppearances(document)
            page.annotations.add(annotation)
        }
    }

    private fun pruneBookmarks(document: PDDocument, retained: Set<com.tom_roush.pdfbox.cos.COSDictionary>) {
        fun prune(parent: com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode) {
            parent.children().toList().forEach { item ->
                prune(item)
                val page = runCatching { item.findDestinationPage(document) }.getOrNull()
                if (page != null && page.cosObject !in retained) {
                    // Retain nested entries and the outline title, but clear the dead link.
                    item.destination = null as com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDDestination?
                    item.action = null
                }
            }
        }
        document.documentCatalog.documentOutline?.let(::prune)
    }
}
