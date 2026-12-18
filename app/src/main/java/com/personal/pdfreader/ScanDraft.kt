package com.personal.pdfreader

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.AtomicFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.min

internal data class ScanDraft(
    val name: String = "Scan " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HHmm")),
    val pages: List<ScanPage> = emptyList()
)

internal class ScanStore(context: Context) {
    val directory = File(context.filesDir, "scan-draft")
    private val manifest = AtomicFile(File(directory, "draft.json"))

    fun load(): ScanDraft {
        if (!manifest.baseFile.exists() && !File(directory, "draft.json.bak").exists()) return ScanDraft()
        val json = JSONObject(manifest.readFully().toString(Charsets.UTF_8))
        val pages = json.getJSONArray("pages").objects().map { page ->
            val edit = page.getJSONObject("edit")
            ScanPage(
                page.getString("id"), page.getString("source"), ScanMode.valueOf(page.getString("mode")),
                ScanEdit(edit.getJSONArray("corners").floats(), edit.getInt("rotation"),
                    ScanFilter.valueOf(edit.getString("filter")), ScanSize.valueOf(edit.getString("size")),
                    edit.getInt("brightness"), edit.getInt("contrast"),
                    edit.getJSONArray("marks").objects().map {
                        ScanMark(MarkKind.valueOf(it.getString("kind")), it.getJSONArray("points").floats(),
                            it.getInt("color"), it.getDouble("width").toFloat(), it.getInt("opacity"), it.getString("text"))
                    }, edit.optBoolean("shadowCleanup"), edit.optInt("bookCurve")),
                page.optString("side"), page.optInt("half", -1), page.optBoolean("crop"),
                page.optJSONArray("text")?.objects()?.map {
                    ScanLine(it.getString("value"), it.getDouble("left").toFloat(), it.getDouble("top").toFloat(),
                        it.getDouble("right").toFloat(), it.getDouble("bottom").toFloat(),
                        it.getDouble("confidence").toFloat())
                }
            )
        }
        prune(pages)
        return ScanDraft(json.getString("name"), pages)
    }

    fun save(draft: ScanDraft) {
        val pages = draft.pages.map { page ->
            val edit = page.edit
            JSONObject().put("id", page.id).put("source", page.source).put("mode", page.mode.name)
                .put("side", page.side).put("half", page.bookHalf).put("crop", page.needsCrop)
                .put("edit", JSONObject().put("corners", JSONArray(edit.corners)).put("rotation", edit.rotation)
                    .put("filter", edit.filter.name).put("size", edit.size.name)
                    .put("brightness", edit.brightness).put("contrast", edit.contrast)
                    .put("shadowCleanup", edit.shadowCleanup)
                    .put("bookCurve", edit.bookCurve)
                    .put("marks", JSONArray(edit.marks.map {
                        JSONObject().put("kind", it.kind.name).put("points", JSONArray(it.points))
                            .put("color", it.color).put("width", it.width.toDouble())
                            .put("opacity", it.opacity).put("text", it.text)
                    })))
                .put("text", page.text?.let { lines -> JSONArray(lines.map {
                    JSONObject().put("value", it.value).put("left", it.left.toDouble())
                        .put("top", it.top.toDouble()).put("right", it.right.toDouble())
                        .put("bottom", it.bottom.toDouble()).put("confidence", it.confidence.toDouble())
                }) })
        }
        val bytes = JSONObject().put("name", draft.name).put("pages", JSONArray(pages)).toString().toByteArray()
        val output = manifest.startWrite()
        try {
            output.write(bytes)
            manifest.finishWrite(output)
        } catch (error: Throwable) {
            manifest.failWrite(output)
            throw error
        }
        prune(draft.pages)
    }

    fun source(page: ScanPage) = File(directory, page.source)

    fun newSource(): File {
        check(directory.isDirectory || directory.mkdirs()) { "Could not create private draft storage." }
        return File(directory, "source-${UUID.randomUUID()}")
    }

    private fun prune(pages: List<ScanPage>) {
        val retained = pages.mapTo(hashSetOf()) { it.source }
        directory.listFiles()?.filter { it.name.startsWith("source-") && it.name !in retained }?.forEach(File::delete)
    }

    private fun JSONArray.floats() = (0 until length()).map { getDouble(it).toFloat() }
    private fun JSONArray.objects() = (0 until length()).map(::getJSONObject)
}

internal data class ScanStatus(val draft: ScanDraft? = null, val progress: String? = null,
    val error: String? = null, val cancellable: Boolean = false)

internal class ScanModel(application: Application) : AndroidViewModel(application) {
    val store = ScanStore(application)
    val state = MutableStateFlow(ScanStatus(progress = "Opening draft…"))
    val finished = MutableStateFlow<ScanOutput?>(null)
    val prepared = MutableStateFlow<Pair<ScanOutput, Boolean>?>(null)
    var staged: ScanOutput? = null
    var editingPage: String? = null
    var pendingEdit: ScanEdit? = null
    private var job: Job? = null
    private var draft: ScanDraft? = null

    init {
        job = viewModelScope.launch {
            try {
                draft = withContext(Dispatchers.IO) { store.load() }
                state.value = ScanStatus(draft)
            } catch (error: IOException) {
                state.value = ScanStatus(error = "Could not restore the scan draft. Check device storage and reopen StillRead.")
            } catch (error: org.json.JSONException) {
                state.value = ScanStatus(error = "The draft index is damaged. Original captures remain in private storage.")
            }
        }
    }

    fun clearError() { state.value = state.value.copy(error = null) }
    fun cancel() { if (state.value.cancellable) job?.cancel() }

    fun update(progress: String = "Updating draft…", change: (ScanDraft) -> ScanDraft) =
        run(progress) { commit(change(requireNotNull(draft))) }

    fun import(uris: List<Uri>, mode: ScanMode, retake: String?) = run("Importing images…", cancellable = true) {
        uris.forEachIndexed { index, uri ->
            coroutineContext.ensureActive()
            report("Importing image ${index + 1} of ${uris.size}…")
            add(mode, retake.takeIf { index == 0 }) { target ->
                val resolver = getApplication<Application>().contentResolver
                val input = resolver.openInputStream(uri) ?: throw IOException("Could not open this image.")
                input.use { from -> target.outputStream().use { from.copyTo(it) } }
            }
        }
    }

    fun capture(file: File, mode: ScanMode, retake: String?) = run("Adding capture…") {
        try {
            add(mode, retake) { file.copyTo(it) }
        } finally {
            file.delete()
        }
    }

    fun recognize(language: ScanLanguage, onlyPage: String? = null) =
        run("Starting offline recognition…", cancellable = true) {
            var working = requireNotNull(draft)
            val pages = working.pages.filter { onlyPage == null && it.text == null || it.id == onlyPage }
            ScanOcr(language).use { ocr ->
                pages.forEachIndexed { index, page ->
                    coroutineContext.ensureActive()
                    report("Recognizing page ${index + 1} of ${pages.size}…")
                    val bitmap = ScanImages.render(store.source(page), page.edit, 2600)
                    val lines = try { ScanExport.visibleLines(page, ocr.lines(bitmap)) }
                        finally { bitmap.recycle() }
                    coroutineContext.ensureActive()
                    working = working.copy(pages = working.pages.map {
                        if (it.id == page.id) it.copy(text = lines) else it
                    })
                    commit(working)
                }
            }
        }

    fun importPdf(uri: Uri) = run("Opening the PDF copy…", cancellable = true) {
        val original = PdfPageFiles.copyFrom(getApplication<Application>(), uri)
        try {
            val descriptor = ParcelFileDescriptor.open(original, ParcelFileDescriptor.MODE_READ_ONLY)
            val renderer = try { PdfRenderer(descriptor) } catch (error: Exception) {
                descriptor.close()
                throw IOException("Could not read the PDF. Choose an unlocked PDF.", error)
            }
            renderer.use {
                check(it.pageCount + requireNotNull(draft).pages.size <= 100) {
                    "Import would exceed 100 pages. Start an empty draft or use a smaller PDF."
                }
                for (index in 0 until it.pageCount) {
                    coroutineContext.ensureActive()
                    report("Importing PDF page ${index + 1} of ${it.pageCount}…")
                    val source = store.newSource()
                    try {
                        it.openPage(index).use { page ->
                            val scale = min(3f, ScanExport.renderLimit().toFloat() / max(page.width, page.height))
                            val image = Bitmap.createBitmap(max(1, (page.width * scale).toInt()),
                                max(1, (page.height * scale).toInt()), Bitmap.Config.ARGB_8888)
                            try {
                                image.eraseColor(Color.WHITE)
                                page.render(image, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                                source.outputStream().use { stream ->
                                    check(image.compress(Bitmap.CompressFormat.PNG, 100, stream)) { "Could not store PDF page." }
                                }
                            } finally { image.recycle() }
                        }
                        val working = requireNotNull(draft)
                        commit(working.copy(pages = working.pages + ScanPage(
                            UUID.randomUUID().toString(), source.name, ScanMode.Document, ScanEdit()
                        )))
                    } catch (error: Throwable) {
                        if (draft?.pages?.none { page -> page.source == source.name } == true) source.delete()
                        throw error
                    }
                }
            }
        } finally { original.delete() }
    }

    private suspend fun add(mode: ScanMode, retake: String?, transfer: (File) -> Unit) {
        val previous = requireNotNull(draft)
        val old = previous.pages.firstOrNull { it.id == retake }
        val actualMode = old?.mode ?: mode
        val target = store.newSource()
        try {
            transfer(target)
            val sample = ScanImages.decode(target, 480)
            val (detected, spine) = try {
                ScanImages.quad(sample) to if (actualMode == ScanMode.Book) ScanImages.spine(sample) else .5f
            } finally { sample.recycle() }
            val quad = detected ?: fullScanQuad
            val filter = when (actualMode) {
                ScanMode.Whiteboard -> ScanFilter.Board
                ScanMode.Receipt -> ScanFilter.Light
                else -> ScanFilter.Original
            }
            val side = old?.side ?: if (actualMode == ScanMode.Id) {
                if (previous.pages.count { it.mode == ScanMode.Id } % 2 == 0) "Front" else "Back"
            } else ""
            fun page(corners: List<Float>, half: Int = -1) = ScanPage(
                old?.id ?: UUID.randomUUID().toString(), target.name, actualMode,
                ScanEdit(corners = corners, filter = filter, size = old?.edit?.size ?: ScanSize.Original),
                side, half, detected == null || quad.any { it <= .008f || it >= .992f }
            )
            val halves = ScanImages.halves(quad, spine, spine)
            val pages = when {
                old != null -> previous.pages.map {
                    if (it.id != old.id) it else page(
                        when (old.bookHalf) { 0 -> halves.first; 1 -> halves.second; else -> quad }, old.bookHalf
                    )
                }
                actualMode == ScanMode.Book -> previous.pages + listOf(page(halves.first, 0), page(halves.second, 1))
                else -> previous.pages + page(quad)
            }
            check(pages.size <= 100) { "This draft already has the maximum of 100 pages." }
            commit(previous.copy(pages = pages))
        } catch (error: Throwable) {
            if (draft?.pages?.none { it.source == target.name } == true) target.delete()
            throw error
        }
    }

    suspend fun commit(next: ScanDraft) {
        store.save(next)
        draft = next
    }

    fun report(progress: String) { state.value = state.value.copy(progress = progress) }

    fun run(progress: String, cancellable: Boolean = false, work: suspend () -> Unit): Boolean {
        if (job?.isActive == true || draft == null) return false
        state.value = ScanStatus(draft, progress, cancellable = cancellable)
        job = viewModelScope.launch {
            var error: String? = null
            try {
                withContext(Dispatchers.IO) { work() }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                error = failure.localizedMessage ?: "Could not complete the operation. Try again."
            } catch (_: OutOfMemoryError) {
                error = "This page exceeds available memory. Try a smaller image."
            } finally {
                state.value = ScanStatus(draft, error = error)
            }
        }
        return true
    }
}
