package com.personal.pdfreader

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ScanExportTest {
    @Test fun importsCompatibleAssistantModel() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".verification"))
        val name = InstrumentationRegistry.getArguments().getString("assistantFixture")
        org.junit.Assume.assumeTrue("A local CPU model fixture was supplied", name == "fixture.task")
        val fixture = File(context.cacheDir, "scan-share/verification/$name")
        assertTrue(fixture.isFile)
        val model = ScanLocalAssistant.file(context)
        assertTrue("Keep this check separate from an existing model", !model.exists())
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.scan-files", fixture)
        try {
            ScanLocalAssistant.install(context, uri) {}
            assertEquals(fixture.length(), model.length())
            assertTrue(ScanLocalAssistant.details(context).startsWith("Model ready"))
            assertTrue(ScanLocalAssistant.generate(context, "Summarize this in one sentence.",
                "Page 1 · StillRead works offline.").isNotBlank())
        } finally {
            model.delete()
        }
    }

    @Test fun bundledLatinLanguageSmokeTest() {
        val fixtures = mapOf(
            "English" to "The document is ready",
            "French" to "La réunion commence demain",
            "Spanish" to "La información está disponible",
            "German" to "Die Prüfung ist abgeschlossen",
            "Italian" to "Questa pagina è importante",
            "Portuguese" to "A informação está disponível",
            "Dutch" to "Dit document is duidelijk",
            "Swedish" to "Det här är dagens rapport",
            "Norwegian" to "Dette er vår nye rapport",
            "Danish" to "Det er en særlig dag",
            "Finnish" to "Tämä on uusi asiakirja",
            "Polish" to "To jest ważna informacja",
            "Czech" to "Dnes máme důležitou zprávu",
            "Slovak" to "Toto je dôležitá správa",
            "Hungarian" to "Az új jelentés elkészült",
            "Romanian" to "Această informație este importantă",
            "Turkish" to "Bugün önemli bir toplantı var",
            "Vietnamese" to "Thông tin đã được cập nhật"
        )
        val image = Bitmap.createBitmap(1320, 180, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 55f }
        val failures = mutableListOf<String>()
        try {
            ScanOcr(ScanLanguage.Latin).use { ocr ->
                fixtures.forEach { (language, expected) ->
                    canvas.drawColor(Color.WHITE)
                    canvas.drawText(expected, 25f, 120f, paint)
                    val actual = ocr.lines(image).joinToString(" ") { it.value }
                    fun normalized(value: String) =
                        java.text.Normalizer.normalize(value.trim().lowercase(), java.text.Normalizer.Form.NFC)
                            .replace(Regex("\\s+"), " ")
                    val target = normalized(expected)
                    val result = normalized(actual)
                    if (target != result) android.util.Log.i("StillReadOCR", "$language: $actual")
                    if (editDistance(target, result) > 2) failures.add("$language: $actual")
                }
            }
        } finally {
            image.recycle()
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    private fun editDistance(initial: String, final: String): Int {
        var previous = IntArray(final.length + 1) { it }
        for ((i, expected) in initial.withIndex()) {
            val current = IntArray(final.length + 1)
            current[0] = i + 1
            for ((j, actual) in final.withIndex()) {
                val cost = if (expected == actual) 0 else 1
                current[j + 1] = minOf(current[j] + 1, previous[j + 1] + 1, previous[j] + cost)
            }
            previous = current
        }
        return previous.last()
    }

    @Test fun recognizedTextRedactionPasswordsAndOffice() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".verification")) {
            "Use -PstillreadIsolatedInstall to keep fixture data separate from personal drafts."
        }
        val store = ScanStore(context)
        val source = store.newSource()
        val image = Bitmap.createBitmap(1000, 740, Bitmap.Config.ARGB_8888)
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 60f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        Canvas(image).apply {
            drawColor(Color.WHITE)
            drawText("StillRead scan", 75f, 140f, text)
            drawText("Amount", 560f, 140f, text)
            drawText("Paper", 75f, 225f, text)
            drawText("100", 560f, 225f, text)
            drawText("नमस्ते दुनिया", 75f, 320f, text)
            drawText("REDACTTEST", 75f, 490f, text)
        }
        try {
            source.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            val en = ScanOcr(ScanLanguage.Latin).use { it.lines(image) }
            val hi = ScanOcr(ScanLanguage.Devanagari).use { it.lines(image) }
            assertTrue(en.toString(), en.any { it.value.contains("StillRead", ignoreCase = true) })
            assertTrue(hi.toString(), hi.any { it.value.contains("नमस्ते") })
            val recognized = listOf(
                ScanLine("StillRead scan", .075f, .13f, .43f, .20f, 1f),
                ScanLine("Amount", .56f, .13f, .78f, .20f, 1f),
                ScanLine("Paper", .075f, .24f, .24f, .31f, 1f),
                ScanLine("100", .56f, .24f, .66f, .31f, 1f)
            ) + hi.filter { it.value.contains("नमस्ते") } +
                ScanLine("REDACTTEST", .07f, .58f, .48f, .67f, 1f)
            val page = ScanPage("fixture", source.name, ScanMode.Document,
                ScanEdit(marks = listOf(ScanMark(MarkKind.Redact, listOf(.05f, .56f, .54f, .70f), Color.BLACK, .01f))),
                text = recognized)
            val draft = ScanDraft("Verification", listOf(page))
            val folder = File(context.cacheDir, "verification").apply { mkdirs() }
            fun output(name: String, format: ScanFormat) =
                ScanOutput(File(folder, "$name.${format.suffix}"), format, name)
            val pdf = output("searchable", ScanFormat.Pdf)
            ScanExport.pdf(context, draft, store, pdf, true, 94, "", {})
            ScanExport.pdf(context, draft, store, output("locked", ScanFormat.Pdf), false, 50, "stillread-test", {})
            for (format in listOf(ScanFormat.Word, ScanFormat.Excel, ScanFormat.PowerPoint)) {
                ScanOffice.write(draft, store, output("office", format), {})
            }
            assertTrue(pdf.file.length() > 1000)
            assertTrue(ScanExport.visibleLines(page).none { it.value == "REDACTTEST" })
        } finally {
            image.recycle()
            source.delete()
        }
    }

    @Test fun bookBatchRetakeAndOcrCancellationPreserveDraft() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".verification"))
        val store = ScanStore(context)
        store.save(ScanDraft())
        val bitmap = Bitmap.createBitmap(600, 420, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 42f; color = Color.BLACK }
        Canvas(bitmap).apply {
            drawColor(Color.WHITE)
            drawRect(294f, 0f, 306f, 420f, paint)
            drawText("Left page", 38f, 180f, paint)
            drawText("Right page", 340f, 180f, paint)
        }
        fun capture(): File = File.createTempFile("fixture-", ".png", context.cacheDir).apply {
            outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
        val model = withContext(Dispatchers.Main) { ScanModel(context.applicationContext as Application) }
        suspend fun idle() = withTimeout(15000) {
            model.state.first { it.progress == null }.also { assertEquals(it.error, null) }.draft!!
        }
        try {
            idle()
            withContext(Dispatchers.Main) { assertTrue(model.capture(capture(), ScanMode.Book, null)) }
            val book = idle()
            assertEquals(listOf(0, 1), book.pages.map { it.bookHalf })
            assertEquals(book.pages[0].edit.corners[2], book.pages[1].edit.corners[0])
            assertTrue(book.pages[0].edit.corners[2] in .35f.. .65f)
            withContext(Dispatchers.Main) { model.update { it.copy(pages = it.pages.reversed()) } }
            assertEquals(listOf(1, 0), idle().pages.map { it.bookHalf })
            withContext(Dispatchers.Main) { model.capture(capture(), ScanMode.Batch, null) }
            val batch = idle()
            assertEquals(ScanMode.Batch, batch.pages.last().mode)
            val last = batch.pages.last()
            withContext(Dispatchers.Main) { model.capture(capture(), ScanMode.Batch, last.id) }
            val retake = idle().pages.last()
            assertEquals(last.id, retake.id)
            assertTrue(last.source != retake.source)
            withContext(Dispatchers.Main) {
                model.update { it.copy(pages = (1..100).map { index -> retake.copy(id = "page-$index") }) }
            }
            assertEquals(100, idle().pages.size)
            withContext(Dispatchers.Main) { assertTrue(model.recognize(ScanLanguage.Latin)) }
            withTimeout(15000) { model.state.first { it.progress?.startsWith("Recognizing page 2 of 100") == true } }
            withContext(Dispatchers.Main) { model.cancel() }
            val after = idle()
            assertEquals(100, after.pages.size)
            assertTrue(after.pages.count { it.text != null } in 1..99)
            val restored = store.load()
            assertEquals(after.pages, restored.pages)
            assertTrue(restored.pages.all { store.source(it).isFile })
        } finally {
            bitmap.recycle()
            withContext(Dispatchers.Main) { model.update { ScanDraft() } }
            idle()
        }
    }
}
