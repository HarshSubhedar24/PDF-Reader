package com.personal.pdfreader

import android.graphics.Bitmap
import kotlinx.coroutines.ensureActive
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.min

internal object ScanOffice {
    private const val office = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private const val types = "http://schemas.openxmlformats.org/package/2006/content-types"
    private const val relationships = "http://schemas.openxmlformats.org/package/2006/relationships"
    private const val word = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private const val sheet = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    private const val slides = "http://schemas.openxmlformats.org/presentationml/2006/main"
    private const val drawing = "http://schemas.openxmlformats.org/drawingml/2006/main"
    private const val slideWidth = 9144000
    private const val slideHeight = 6858000

    // Group positioned OCR lines into rows, then align columns using recurring left edges.
    fun rows(draft: ScanDraft): List<List<String>> = draft.pages.flatMap { page ->
        val positions = ScanExport.visibleLines(page).filter { it.value.isNotBlank() }.sortedBy { it.top }
        val bands = mutableListOf<MutableList<ScanLine>>()
        positions.forEach { line ->
            val band = bands.lastOrNull()
            if (band == null || abs(band.first().top - line.top) > maxOf(.007f, (line.bottom - line.top) * .5f)) {
                bands.add(mutableListOf(line))
            } else band.add(line)
        }
        val columns = mutableListOf<Float>()
        bands.filter { it.size > 1 }.flatten().sortedBy { it.left }.forEach { line ->
            if (columns.none { abs(it - line.left) < .05f }) columns.add(line.left)
        }
        if (columns.size < 2) return@flatMap emptyList()
        bands.filter { it.size > 1 }.map { band ->
            val cells = MutableList(columns.size) { "" }
            band.sortedBy { it.left }.forEach { line ->
                val column = columns.indices.minBy { abs(columns[it] - line.left) }
                cells[column] = (cells[column] + " " + line.value).trim()
            }
            cells
        }
    }

    suspend fun write(draft: ScanDraft, store: ScanStore, output: ScanOutput, progress: (String) -> Unit) {
        ZipOutputStream(output.file.outputStream().buffered()).use { zip ->
            when (output.format) {
                ScanFormat.Word -> zip.word(draft)
                ScanFormat.Excel -> zip.excel(draft)
                ScanFormat.PowerPoint -> zip.presentation(draft, store, progress)
                ScanFormat.Pdf -> error("Use the PDF exporter")
            }
        }
        ZipFile(output.file).use { zip ->
            check(zip.getEntry("[Content_Types].xml") != null && zip.getEntry("_rels/.rels") != null) {
                "The Office package could not be reopened."
            }
        }
    }

    private fun String.xml(): String = codePoints().toArray().joinToString("") { cp ->
        when (cp) {
            38 -> "&amp;"
            60 -> "&lt;"
            62 -> "&gt;"
            34 -> "&quot;"
            39 -> "&apos;"
            9, 10, 13, in 32..0xD7FF, in 0xE000..0xFFFD, in 0x10000..0x10FFFF -> String(Character.toChars(cp))
            else -> ""
        }
    }

    private fun ZipOutputStream.part(name: String, xml: String) {
        putNextEntry(ZipEntry(name))
        write(("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" + xml).toByteArray(Charsets.UTF_8))
        closeEntry()
    }

    private fun ZipOutputStream.content(parts: List<Pair<String, String>>, jpeg: Boolean = false) {
        part("[Content_Types].xml", buildString {
            append("""<Types xmlns="$types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/>""")
            if (jpeg) append("""<Default Extension="jpeg" ContentType="image/jpeg"/>""")
            parts.forEach { (path, type) -> append("""<Override PartName="/$path" ContentType="$type"/>""") }
            append("</Types>")
        })
    }

    private fun ZipOutputStream.rels(path: String, links: List<Pair<String, String>>) =
        part(path, links.mapIndexed { i, (kind, target) ->
            """<Relationship Id="rId${i + 1}" Type="$office/$kind" Target="$target"/>"""
        }.joinToString("", """<Relationships xmlns="$relationships">""", "</Relationships>"))

    private suspend fun ZipOutputStream.word(draft: ScanDraft) {
        val path = "word/document.xml"
        content(listOf(path to "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"))
        rels("_rels/.rels", listOf("officeDocument" to path))
        putNextEntry(ZipEntry(path))
        fun text(xml: String) = write(xml.toByteArray(Charsets.UTF_8))
        text("""<?xml version="1.0" encoding="UTF-8"?><w:document xmlns:w="$word"><w:body>""")
        draft.pages.forEachIndexed { i, page ->
            coroutineContext.ensureActive()
            if (i > 0) text("""<w:p><w:r><w:br w:type="page"/></w:r></w:p>""")
            ScanExport.visibleLines(page).forEach { line ->
                text("""<w:p><w:r><w:t xml:space="preserve">${line.value.xml()}</w:t></w:r></w:p>""")
            }
        }
        text("""<w:sectPr><w:pgSz w:w="12240" w:h="15840"/></w:sectPr></w:body></w:document>""")
        closeEntry()
    }

    private suspend fun ZipOutputStream.excel(draft: ScanDraft) {
        content(listOf(
            "xl/workbook.xml" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml",
            "xl/worksheets/sheet1.xml" to "application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"
        ))
        rels("_rels/.rels", listOf("officeDocument" to "xl/workbook.xml"))
        rels("xl/_rels/workbook.xml.rels", listOf("worksheet" to "worksheets/sheet1.xml"))
        part("xl/workbook.xml", """<workbook xmlns="$sheet" xmlns:r="$office"><sheets><sheet name="Scanned table" sheetId="1" r:id="rId1"/></sheets></workbook>""")
        fun column(index: Int): String {
            var n = index + 1
            val result = StringBuilder()
            while (n > 0) {
                n--
                result.append('A' + n % 26)
                n /= 26
            }
            return result.reverse().toString()
        }
        putNextEntry(ZipEntry("xl/worksheets/sheet1.xml"))
        fun text(xml: String) = write(xml.toByteArray(Charsets.UTF_8))
        text("""<?xml version="1.0" encoding="UTF-8"?><worksheet xmlns="$sheet"><sheetData>""")
        rows(draft).forEachIndexed { i, values ->
            coroutineContext.ensureActive()
            val rowNumber = i + 1
            text("""<row r="$rowNumber">""")
            values.forEachIndexed { j, value ->
                if (value.isNotBlank()) text("""<c r="${column(j)}$rowNumber" t="inlineStr"><is><t xml:space="preserve">${value.xml()}</t></is></c>""")
            }
            text("</row>")
        }
        text("</sheetData></worksheet>")
        closeEntry()
    }

    private fun transform(x: Int, y: Int, width: Int, height: Int) =
        """<a:xfrm><a:off x="$x" y="$y"/><a:ext cx="$width" cy="$height"/></a:xfrm>"""

    private val group = """
        <p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>
        <p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/><a:chOff x="0" y="0"/><a:chExt cx="0" cy="0"/></a:xfrm></p:grpSpPr>
    """.trimIndent()
    private val namespaces = """xmlns:p="$slides" xmlns:a="$drawing" xmlns:r="$office""""

    private suspend fun ZipOutputStream.presentation(draft: ScanDraft, store: ScanStore, progress: (String) -> Unit) {
        val prefix = "application/vnd.openxmlformats-officedocument"
        val pages = draft.pages.indices.map { it + 1 }
        content(listOf(
            "ppt/presentation.xml" to "$prefix.presentationml.presentation.main+xml",
            "ppt/slideMasters/slideMaster1.xml" to "$prefix.presentationml.slideMaster+xml",
            "ppt/slideLayouts/slideLayout1.xml" to "$prefix.presentationml.slideLayout+xml",
            "ppt/theme/theme1.xml" to "$prefix.theme+xml"
        ) + pages.map { "ppt/slides/slide$it.xml" to "$prefix.presentationml.slide+xml" }, jpeg = true)
        rels("_rels/.rels", listOf("officeDocument" to "ppt/presentation.xml"))
        rels("ppt/_rels/presentation.xml.rels", listOf("slideMaster" to "slideMasters/slideMaster1.xml") +
            pages.map { "slide" to "slides/slide$it.xml" })
        val ids = pages.joinToString("") { """<p:sldId id="${255 + it}" r:id="rId${it + 1}"/>""" }
        part("ppt/presentation.xml", """<p:presentation $namespaces><p:sldMasterIdLst><p:sldMasterId id="2147483648" r:id="rId1"/></p:sldMasterIdLst><p:sldIdLst>$ids</p:sldIdLst><p:sldSz cx="$slideWidth" cy="$slideHeight"/><p:notesSz cx="6858000" cy="9144000"/></p:presentation>""")
        rels("ppt/slideMasters/_rels/slideMaster1.xml.rels", listOf(
            "slideLayout" to "../slideLayouts/slideLayout1.xml", "theme" to "../theme/theme1.xml"))
        rels("ppt/slideLayouts/_rels/slideLayout1.xml.rels", listOf("slideMaster" to "../slideMasters/slideMaster1.xml"))
        val tree = "<p:cSld><p:spTree>$group</p:spTree></p:cSld>"
        val map = """<p:clrMap bg1="lt1" tx1="dk1" bg2="lt2" tx2="dk2" accent1="accent1" accent2="accent2" accent3="accent3" accent4="accent4" accent5="accent5" accent6="accent6" hlink="hlink" folHlink="folHlink"/>"""
        val override = "<p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr>"
        part("ppt/slideMasters/slideMaster1.xml", """<p:sldMaster $namespaces>$tree$map<p:sldLayoutIdLst><p:sldLayoutId id="2147483649" r:id="rId1"/></p:sldLayoutIdLst></p:sldMaster>""")
        part("ppt/slideLayouts/slideLayout1.xml", """<p:sldLayout $namespaces type="blank" preserve="1">$tree$override</p:sldLayout>""")
        part("ppt/theme/theme1.xml", theme())
        draft.pages.forEachIndexed { index, page ->
            coroutineContext.ensureActive()
            val n = index + 1
            progress("Writing slide $n of ${pages.size}…")
            val bitmap = ScanImages.render(store.source(page), page.edit, 2300)
            val imageTransform: String
            try {
                val scale = min(4_850_000.0 / bitmap.width, 6_300_000.0 / bitmap.height)
                val width = (bitmap.width * scale).toInt()
                val height = (bitmap.height * scale).toInt()
                imageTransform = transform((5_160_000 - width) / 2, (slideHeight - height) / 2, width, height)
                putNextEntry(ZipEntry("ppt/media/scan$n.jpeg"))
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 88, this))
                closeEntry()
            } finally { bitmap.recycle() }
            rels("ppt/slides/_rels/slide$n.xml.rels", listOf(
                "slideLayout" to "../slideLayouts/slideLayout1.xml", "image" to "../media/scan$n.jpeg"))
            val picture = """<p:pic><p:nvPicPr><p:cNvPr id="2" name="Scan $n"/><p:cNvPicPr/><p:nvPr/></p:nvPicPr><p:blipFill><a:blip r:embed="rId2"/><a:stretch><a:fillRect/></a:stretch></p:blipFill><p:spPr>$imageTransform<a:prstGeom prst="rect"><a:avLst/></a:prstGeom></p:spPr></p:pic>"""
            val text = ScanExport.visibleLines(page).filter { it.value.isNotBlank() }.joinToString("") {
                """<a:p><a:r><a:rPr sz="1200"/><a:t>${it.value.xml()}</a:t></a:r></a:p>"""
            }.ifEmpty { "<a:p/>" }
            val textFrame = """<p:sp><p:nvSpPr><p:cNvPr id="3" name="Recognized text"/><p:cNvSpPr txBox="1"/><p:nvPr/></p:nvSpPr><p:spPr>${transform(5_200_000, 250_000, 3_670_000, 6_330_000)}<a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:noFill/></p:spPr><p:txBody><a:bodyPr wrap="square"><a:normAutofit/></a:bodyPr><a:lstStyle/>$text</p:txBody></p:sp>"""
            part("ppt/slides/slide$n.xml", """<p:sld $namespaces><p:cSld><p:spTree>$group$picture$textFrame</p:spTree></p:cSld>$override</p:sld>""")
        }
    }

    private fun theme(): String {
        val colors = listOf("dk1" to "102B25", "lt1" to "FFFFFF", "dk2" to "285746", "lt2" to "EDF3EF",
            "accent1" to "285746", "accent2" to "81A45D", "accent3" to "476855", "accent4" to "CEA65C",
            "accent5" to "437687", "accent6" to "8A523D", "hlink" to "1A5FB4", "folHlink" to "7345A3")
            .joinToString("") { (tag, color) -> """<a:$tag><a:srgbClr val="$color"/></a:$tag>""" }
        fun font(tag: String) = """<a:$tag><a:latin typeface="Arial"/><a:ea typeface=""/><a:cs typeface=""/></a:$tag>"""
        val fill = """<a:solidFill><a:schemeClr val="phClr"/></a:solidFill>"""
        val lines = listOf(6350, 12700, 19050).joinToString("") { """<a:ln w="$it">$fill</a:ln>""" }
        return """<a:theme xmlns:a="$drawing" name="StillRead"><a:themeElements><a:clrScheme name="StillRead">$colors</a:clrScheme><a:fontScheme name="StillRead">${font("majorFont")}${font("minorFont")}</a:fontScheme><a:fmtScheme name="StillRead"><a:fillStyleLst>${fill.repeat(3)}</a:fillStyleLst><a:lnStyleLst>$lines</a:lnStyleLst><a:effectStyleLst>${"<a:effectStyle><a:effectLst/></a:effectStyle>".repeat(3)}</a:effectStyleLst><a:bgFillStyleLst>${fill.repeat(3)}</a:bgFillStyleLst></a:fmtScheme></a:themeElements></a:theme>"""
    }
}
