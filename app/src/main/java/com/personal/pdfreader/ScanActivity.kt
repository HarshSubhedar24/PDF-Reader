package com.personal.pdfreader

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ScanActivity : AppCompatActivity() {
    internal lateinit var model: ScanModel
    internal lateinit var stage: FrameLayout
    private lateinit var title: TextView
    private lateinit var progressRow: LinearLayout
    private lateinit var cancel: MaterialButton
    private var camera: ScanCamera? = null
    private var mode = ScanMode.Document
    private var permissionAttempted = false
    private var cameraReady = false
    private var auto = false
    private var paused = false
    private var torch = false
    private var taking = false
    private var review = false
    private var retake: String? = null
    private var selectedId: String? = null
    private var displayed: ScanDraft? = null
    private var captureCount: MaterialButton? = null
    private var captureThumb: ImageView? = null
    private var thumbnailJob: Job? = null
    private var shutter: MaterialButton? = null
    private var modeGuide: TextView? = null
    private var editor: ScanEditor? = null
    private var reviewCanvas: ScanCanvas? = null
    private var buildJob: Job? = null
    private var pickerOpen = false

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (!review) showCapture()
        if (!allowed) tell("Camera access is off. You can still import images.")
    }
    private val cameraSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (!review && displayed != null) showCapture()
    }
    private val importImages = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        pickerOpen = false
        if (uris.isNotEmpty()) {
            if (retake != null) review = true
            model.import(if (retake != null) uris.take(1) else uris, mode, retake)
        }
    }
    private val importPdf = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        pickerOpen = false
        if (uri != null) {
            review = true
            model.importPdf(uri)
        }
    }
    private val importModel = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        pickerOpen = false
        if (uri != null) model.run("Importing local model…", cancellable = true) {
            ScanLocalAssistant.install(applicationContext, uri, model::report)
            withContext(Dispatchers.Main) { if (!isDestroyed) tell(ScanLocalAssistant.details(this@ScanActivity)) }
        }
    }
    private val saveFile = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        pickerOpen = false
        val output = model.staged ?: return@registerForActivityResult
        model.staged = null
        val uri = result.data?.data
        if (result.resultCode == RESULT_OK && uri != null) {
            model.run("Saving ${output.name}…") {
                writePdfCopy(applicationContext, output.file, uri)
                model.finished.value = output
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_scan)
        findViewById<View>(R.id.scan_root).padForSystemBars()
        model = ViewModelProvider(this)[ScanModel::class.java]
        stage = findViewById(R.id.scan_stage)
        title = findViewById(R.id.scan_title)
        progressRow = findViewById(R.id.scan_progress_row)
        cancel = action("Cancel operation") { model.cancel() }
        progressRow.addView(cancel)
        review = savedInstanceState?.getBoolean("review") ?: false
        permissionAttempted = savedInstanceState?.getBoolean("permission")
            ?: getPreferences(MODE_PRIVATE).getBoolean("requested_camera", false)
        pickerOpen = savedInstanceState?.getBoolean("picker") ?: false
        mode = savedInstanceState?.getString("mode")?.let(ScanMode::valueOf) ?: ScanMode.Document
        retake = savedInstanceState?.getString("retake")
        selectedId = savedInstanceState?.getString("selection")
        auto = savedInstanceState?.getBoolean("auto") ?: false
        paused = savedInstanceState?.getBoolean("paused") ?: false
        findViewById<View>(R.id.scan_back).setOnClickListener { goBack() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goBack()
        })
        lifecycleScope.launch {
            model.state.collect { state ->
                progressRow.visibility = if (state.progress != null) View.VISIBLE else View.GONE
                findViewById<TextView>(R.id.scan_progress_text).text = state.progress
                cancel.visibility = if (state.cancellable) View.VISIBLE else View.GONE
                shutter?.isEnabled = cameraReady && state.progress == null && !paused && !taking
                val draft = state.draft
                if (draft != null && displayed != draft) {
                    displayed = draft
                    if (editor == null) {
                        val editing = draft.pages.firstOrNull { it.id == model.editingPage }
                        if (editing != null) openEditor(editing)
                        else if (review && state.progress == null) showReview()
                        else if (stage.childCount == 0) showCapture()
                        else updateCapture(draft)
                    }
                }
                if (review && retake != null && state.progress == null && draft != null) {
                    retake = null
                    showReview()
                }
                state.error?.let { tell(it); model.clearError() }
            }
        }
        lifecycleScope.launch {
            model.finished.collect { output ->
                if (output != null) {
                    model.finished.value = null
                    showSaved(output)
                }
            }
        }
        lifecycleScope.launch {
            model.prepared.collect { prepared ->
                if (prepared != null) {
                    model.prepared.value = null
                    saveOutput(prepared.first, prepared.second)
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("review", review)
        outState.putBoolean("permission", permissionAttempted)
        outState.putBoolean("picker", pickerOpen)
        outState.putString("mode", mode.name)
        outState.putString("retake", retake)
        outState.putString("selection", selectedId)
        outState.putBoolean("auto", auto)
        outState.putBoolean("paused", paused)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        clearStage()
        super.onDestroy()
    }

    private fun goBack() {
        when {
            editor != null -> editor?.cancel()
            retake != null -> { retake = null; showReview() }
            review -> showCapture()
            else -> finish()
        }
    }

    private fun clearStage() {
        camera?.close()
        camera = null
        shutter = null
        captureCount = null
        modeGuide = null
        captureThumb = null
        cameraReady = false
        taking = false
        thumbnailJob?.cancel()
        buildJob?.cancel()
        reviewCanvas?.bitmap = null
        reviewCanvas = null
        editor?.close()
        editor = null
        stage.removeAllViews()
    }

    private fun showCapture() {
        val draft = displayed ?: return
        clearStage()
        review = false
        title.text = if (retake != null) "Retake page" else getString(R.string.scan_pdf)
        val content = column().apply { setPadding(dp(12), dp(4), dp(12), dp(6)) }
        stage.addView(content, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val previewBox = FrameLayout(this).apply { setBackgroundColor(0xff102b25.toInt()) }
        content.addView(previewBox, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        val preview = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        val outline = ScanOutline(this).apply { mode = this@ScanActivity.mode }
        previewBox.addView(preview, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        previewBox.addView(outline, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val cameraMessage = label("Starting camera…").apply {
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(12), dp(20), dp(12))
            setTextColor(Color.WHITE)
        }
        previewBox.addView(cameraMessage, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
        modeGuide = label("").also { content.addView(it) }
        val controls = row().also { scrollRow(content, it) }
        controls.addView(action(mode.label) {
            if (retake != null || !idle()) return@action
            choose("Capture mode", ScanMode.entries.map { it.label }) {
                mode = ScanMode.entries[it]
                paused = false
                showCapture()
            }
        }.apply { isEnabled = retake == null })
        val autoButton = action(if (auto) "Auto on" else "Auto off") {
            auto = !auto
            camera?.automatic = auto && !paused && mode != ScanMode.Qr
            text = if (auto) "Auto on" else "Auto off"
        }.apply { visibility = View.GONE }
        controls.addView(autoButton)
        val torchButton = action("Torch off") {
            torch = !torch
            camera?.torch(torch)
            text = if (torch) "Torch on" else "Torch off"
        }.apply { visibility = View.GONE }
        controls.addView(torchButton)
        val pauseButton = action(if (paused) "Resume" else "Pause") {
            paused = !paused
            camera?.automatic = auto && !paused
            shutter?.isEnabled = cameraReady && !paused && !taking && model.state.value.progress == null
            text = if (paused) "Resume" else "Pause"
        }.apply { visibility = View.GONE }
        controls.addView(pauseButton)
        val primary = row().also { content.addView(it) }
        primary.addView(action("Import") {
            if (!idle()) return@action
            if (retake != null) pickImages()
            else choose("Import into scan", listOf("Images", "PDF as page images")) { choice ->
                if (choice == 0) pickImages()
                else AlertDialog.Builder(this@ScanActivity).setTitle("Rasterize a PDF copy?")
                    .setMessage("Importing as page images removes the copy’s searchable text, links and form fields. Use Open PDF and the existing editor to keep compatible PDF content.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Choose PDF") { _, _ ->
                        pickerOpen = true
                        launchPicker { importPdf.launch(arrayOf("application/pdf")) }
                    }
                    .show()
            }
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        shutter = action(if (mode == ScanMode.Qr) "Read QR" else "Capture") { shoot() }.also {
            it.isEnabled = false
            primary.addView(it, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        val reviewCell = row()
        captureThumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }.also { reviewCell.addView(it, LinearLayout.LayoutParams(dp(36), dp(36))) }
        captureCount = action("") { if (idle()) showReview() }.also { reviewCell.addView(it) }
        primary.addView(reviewCell)
        updateCapture(draft)
        when {
            !packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) -> {
                cameraMessage.text = "Camera unavailable. Select Import to add images."
            }
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED -> {
                cameraMessage.text = "Camera access is off. Import images or enable the camera."
                controls.addView(action("Enable camera") {
                    if (permissionAttempted && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                        launchPicker {
                            cameraSettings.launch(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", packageName, null)))
                        }
                    } else requestCamera()
                })
                if (!permissionAttempted) {
                    requestCamera()
                }
            }
            else -> {
                torch = false
                camera = ScanCamera(this, preview, outline, { ready, flash ->
                    cameraReady = ready
                    cameraMessage.visibility = if (ready) View.GONE else View.VISIBLE
                    if (!ready) cameraMessage.text = "Camera unavailable. Select Import to add images."
                    autoButton.visibility = if (ready && mode != ScanMode.Qr) View.VISIBLE else View.GONE
                    pauseButton.visibility = if (ready && mode == ScanMode.Batch) View.VISIBLE else View.GONE
                    torchButton.visibility = if (flash) View.VISIBLE else View.GONE
                    shutter?.isEnabled = ready && idle() && !paused
                }, ::tell, ::shoot).also { it.automatic = auto && !paused && mode != ScanMode.Qr; it.start() }
            }
        }
    }

    private fun pickImages() {
        pickerOpen = true
        launchPicker { importImages.launch(arrayOf("image/*")) }
    }

    private fun requestCamera() {
        permissionAttempted = true
        getPreferences(MODE_PRIVATE).edit().putBoolean("requested_camera", true).apply()
        askCamera.launch(Manifest.permission.CAMERA)
    }

    private fun updateCapture(draft: ScanDraft) {
        captureCount?.apply {
            text = resources.getQuantityString(R.plurals.scan_pages, draft.pages.size, draft.pages.size)
            isEnabled = draft.pages.isNotEmpty()
        }
        modeGuide?.text = if (mode == ScanMode.Id && draft.pages.count { it.mode == ScanMode.Id } % 2 == 1) {
            "Back of ID · Flip the card and capture the back."
        } else mode.guidance
        val thumb = captureThumb ?: return
        thumbnailJob?.cancel()
        thumbnailJob = lifecycleScope.launch {
            val page = draft.pages.lastOrNull()
            thumb.setImageBitmap(page?.let { previewBitmap(it, 120) })
            thumb.visibility = if (page == null) View.GONE else View.VISIBLE
        }
    }

    private fun shoot() {
        if (!idle() || !cameraReady || taking || paused) return
        if (mode != ScanMode.Qr && (displayed?.pages?.size ?: 0) >= (if (mode == ScanMode.Book) 99 else 100) &&
            retake == null) {
            camera?.automatic = false
            tell("The draft has reached its 100-page limit.")
            return
        }
        taking = camera?.shoot { file ->
            taking = false
            if (mode == ScanMode.Qr) {
                if (!model.run("Reading QR code…") {
                    val value = readScanQr(file)
                    withContext(Dispatchers.Main) {
                        if (value == null) tell("No QR code found. Move closer and try again.")
                        else showQr(value)
                    }
                }) file.delete()
            } else {
                if (retake != null) review = true
                if (!model.capture(file, mode, retake)) file.delete()
            }
        } == true
        shutter?.isEnabled = !taking
    }

    private fun showQr(value: String) {
        val dialog = AlertDialog.Builder(this).setTitle("QR result").setMessage(value)
            .setNegativeButton("Close", null)
            .setNeutralButton("Copy") { _, _ ->
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("QR result", value))
            }
        val uri = Uri.parse(value)
        if (uri.scheme in listOf("https", "http") && !uri.host.isNullOrBlank()) {
            dialog.setPositiveButton("Open link") { _, _ -> launchPicker { startActivity(Intent(Intent.ACTION_VIEW, uri)) } }
        }
        dialog.show()
    }

    internal fun showReview() {
        val draft = model.state.value.draft ?: return
        displayed = draft
        clearStage()
        model.editingPage = null
        model.pendingEdit = null
        review = true
        title.text = "Review scan"
        val content = column().apply { setPadding(dp(12), 0, dp(12), dp(6)) }
        stage.addView(content, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val filename = action(draft.name) {
            if (!idle()) return@action
            editText("PDF filename", draft.name) { name ->
                if (name.isNotBlank()) model.update { it.copy(name = name.trim()) }
            }
        }
        content.addView(filename)
        val page = draft.pages.firstOrNull { it.id == selectedId } ?: draft.pages.firstOrNull()
        selectedId = page?.id
        if (page == null) {
            content.addView(label("Add captures or import images to start a scan."),
                LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            content.addView(action("Keep scanning") { showCapture() })
            return
        }
        val index = draft.pages.indexOf(page)
        val pageLabel = buildString {
            append("Page ${index + 1} of ${draft.pages.size}")
            if (page.side.isNotEmpty()) append(" · ${page.side}")
            if (page.needsCrop) append(" · Check crop")
        }
        content.addView(label(pageLabel))
        val canvas = ScanCanvas(this).apply {
            contentDescription = pageLabel
            setBackgroundColor(0xff102b25.toInt())
        }
        reviewCanvas = canvas
        content.addView(canvas, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        buildJob = lifecycleScope.launch { canvas.bitmap = previewBitmap(page, 1400) }
        val thumbs = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@ScanActivity, RecyclerView.HORIZONTAL, false)
            adapter = Thumbnails(draft.pages)
            scrollToPosition(index)
        }
        content.addView(thumbs, LinearLayout.LayoutParams(MATCH_PARENT, dp(76)))
        val pageTools = row().also { scrollRow(content, it) }
        pageTools.addView(action("Edit page") { if (idle()) openEditor(page) })
        pageTools.addView(action("Page actions") { if (idle()) pageMenu(draft, page) })
        val actions = row().also { scrollRow(content, it) }
        actions.addView(action("Keep scanning") { if (idle()) showCapture() })
        actions.addView(action("Save PDF") { if (idle()) exportOptions(draft, false) })
        actions.addView(action("Share") { if (idle()) exportOptions(draft, true) })
        actions.addView(action("Digitize") { if (idle()) digitize(draft) })
        if (draft.pages.any { it.text != null }) {
            actions.addView(action("Document assistant") { if (idle()) assistant(draft) })
        }
    }

    private fun openEditor(page: ScanPage) {
        clearStage()
        model.editingPage = page.id
        title.text = "Edit page"
        editor = ScanEditor(this, page, model.store, ::showReview) { edit ->
            if (model.update { draft -> draft.copy(pages = draft.pages.map {
                    if (it.id != page.id || it.edit == edit) it else it.copy(
                        edit = edit, text = it.text.takeIf { _ -> it.edit.copy(size = edit.size) == edit },
                        needsCrop = it.needsCrop && it.edit.corners == edit.corners)
                }) }) showReview()
        }
    }

    private fun pageMenu(draft: ScanDraft, page: ScanPage) {
        val index = draft.pages.indexOf(page)
        val options = mutableListOf<Pair<String, () -> Unit>>()
        if (index > 0) options.add("Move earlier" to { move(index, index - 1) })
        if (index < draft.pages.lastIndex) options.add("Move later" to { move(index, index + 1) })
        options.add("Retake in place" to { retake = page.id; mode = page.mode; showCapture() })
        options.add("Delete page" to {
            AlertDialog.Builder(this).setTitle("Delete this page?")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete") { _, _ ->
                    selectedId = draft.pages.getOrNull(index + 1)?.id ?: draft.pages.getOrNull(index - 1)?.id
                    model.update { value -> value.copy(pages = value.pages.filterNot { it.id == page.id }) }
                }.show()
        })
        val sibling = draft.pages.firstOrNull { it.source == page.source && it.id != page.id }
        if (sibling != null && page.bookHalf >= 0) {
            options.add("Reverse book page order" to {
                model.update { value -> value.copy(pages = value.pages.map {
                    when (it.id) { page.id -> sibling; sibling.id -> page; else -> it }
                }) }
            })
            options.add("Adjust book spine" to { spineEditor(page, sibling) })
        }
        if (page.text != null) options.add("Correct recognized text" to { correctText(page) })
        options.add((if (page.text == null) "Digitize this page" else "Re-digitize this page") to {
            digitize(draft, page.id)
        })
        if (page.mode == ScanMode.Business) options.add("Review contact details" to { contact(page) })
        if (draft.pages.size > 1) options.add("Clear draft" to {
            AlertDialog.Builder(this).setTitle("Delete all pages in this draft?")
                .setNegativeButton("Cancel", null).setPositiveButton("Delete draft") { _, _ ->
                    model.update { ScanDraft() }
                }.show()
        })
        choose("Page actions", options.map { it.first }) { options[it].second() }
    }

    private fun move(from: Int, to: Int) {
        model.update { draft -> draft.copy(pages = draft.pages.toMutableList().apply { add(to, removeAt(from)) }) }
    }

    private fun spineEditor(page: ScanPage, other: ScanPage) {
        val left = if (page.bookHalf == 0) page else other
        val right = if (page.bookHalf == 1) page else other
        val l = left.edit.corners
        val r = right.edit.corners
        val canvas = ScanCanvas(this).apply {
            minimumHeight = dp(300)
            guides = l.subList(2, 6)
            contentDescription = "Drag the two ends of the book spine"
        }
        val job = lifecycleScope.launch {
            canvas.bitmap = withContext(Dispatchers.IO) { ScanImages.decode(model.store.source(left), 1100) }
        }
        AlertDialog.Builder(this).setTitle("Adjust book spine").setView(canvas)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Apply") { _, _ ->
                val guide = canvas.guides ?: return@setPositiveButton
                val newLeft = l.take(2) + guide + l.takeLast(2)
                val newRight = guide.take(2) + r.subList(2, 6) + guide.takeLast(2)
                if (!ScanImages.validQuad(newLeft) || !ScanImages.validQuad(newRight)) {
                    tell("Keep the spine between the two outer page edges.")
                } else if ((left.edit.marks + right.edit.marks).isNotEmpty()) {
                    tell("Remove both pages’ markup before adjusting the spine.")
                } else model.update { draft -> draft.copy(pages = draft.pages.map {
                    when (it.id) {
                        left.id -> it.copy(edit = it.edit.copy(corners = newLeft), text = null)
                        right.id -> it.copy(edit = it.edit.copy(corners = newRight), text = null)
                        else -> it
                    }
                }) }
            }.create().apply {
                setOnDismissListener { job.cancel(); canvas.bitmap = null }
            }.show()
    }

    internal fun saveOutput(output: ScanOutput, share: Boolean) {
        if (share) { share(output); return }
        model.staged = output
        pickerOpen = true
        launchPicker {
            saveFile.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(output.format.mime).putExtra(Intent.EXTRA_TITLE, output.name))
        }
    }

    private fun outputUri(output: ScanOutput) =
        FileProvider.getUriForFile(this, "$packageName.scan-files", output.file)

    private fun showSaved(output: ScanOutput) {
        val dialog = AlertDialog.Builder(this).setTitle("Saved").setMessage(output.name)
            .setNegativeButton("Done", null).setNeutralButton("Share") { _, _ -> share(output) }
        if (output.format == ScanFormat.Pdf) {
            dialog.setPositiveButton("Open in StillRead") { _, _ ->
                startActivity(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_VIEW)
                    .setDataAndType(outputUri(output), output.format.mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            }
        }
        dialog.show()
    }

    private fun share(output: ScanOutput) = launchPicker { shareReadOnly(outputUri(output), output.format.mime) }

    internal fun idle() = model.state.value.progress == null && !taking && !pickerOpen
    internal fun chooseAssistantModel() {
        pickerOpen = true
        launchPicker { importModel.launch(arrayOf("*/*")) }
    }
    internal fun tell(message: String) { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
    internal fun dp(value: Int) = (resources.displayMetrics.density * value + .5f).toInt()
    internal fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    internal fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    internal fun label(value: String) = TextView(this).apply { text = value; setPadding(dp(4), dp(5), dp(4), dp(5)) }
    internal fun action(value: String, onClick: MaterialButton.() -> Unit) = MaterialButton(this).apply {
        text = value
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(5) }
    }
    internal fun scrollRow(parent: LinearLayout, content: LinearLayout) {
        parent.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(content)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
    internal fun choose(heading: String, items: List<String>, choice: (Int) -> Unit) {
        AlertDialog.Builder(this).setTitle(heading).setItems(items.toTypedArray()) { _, index -> choice(index) }
            .setNegativeButton("Cancel", null).show()
    }
    internal fun editText(heading: String, initial: String, done: (String) -> Unit) {
        val edit = EditText(this).apply { setText(initial); setSelection(length()) }
        val body = column().apply { setPadding(dp(20), dp(8), dp(20), 0); addView(edit) }
        AlertDialog.Builder(this).setTitle(heading).setView(body).setPositiveButton("Apply") { _, _ ->
            done(edit.text.toString())
        }.setNegativeButton("Cancel", null).show()
    }

    internal fun launchPicker(action: () -> Unit) {
        try { action() } catch (_: android.content.ActivityNotFoundException) {
            pickerOpen = false
            tell("No compatible app is available.")
        } catch (_: SecurityException) {
            pickerOpen = false
            tell("Android did not grant access. Try choosing the file again.")
        }
    }

    private suspend fun previewBitmap(page: ScanPage, limit: Int) = withContext(Dispatchers.IO) {
        val image = runCatching { ScanImages.render(model.store.source(page), page.edit, limit) }.getOrNull()
        try { ensureActive(); image } catch (cancel: kotlinx.coroutines.CancellationException) {
            image?.recycle()
            throw cancel
        }
    }

    private inner class Thumbnails(private val pages: List<ScanPage>) : RecyclerView.Adapter<Thumb>() {
        override fun getItemCount() = pages.size
        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): Thumb {
            val view = ImageView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(dp(64), dp(70)).apply { marginEnd = dp(6) }
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(4), dp(4), dp(4), dp(4))
            }
            return Thumb(view)
        }
        override fun onBindViewHolder(holder: Thumb, position: Int) {
            val page = pages[position]
            holder.job?.cancel()
            holder.image.setImageDrawable(null)
            holder.image.contentDescription = "Page ${position + 1} ${page.side}".trim()
            holder.image.setBackgroundColor(ContextCompat.getColor(this@ScanActivity,
                if (page.id == selectedId) R.color.home_accent else R.color.search_button_background))
            holder.image.setOnClickListener { if (idle()) { selectedId = page.id; showReview() } }
            holder.job = lifecycleScope.launch { holder.image.setImageBitmap(previewBitmap(page, 150)) }
        }
        override fun onViewRecycled(holder: Thumb) { holder.job?.cancel(); holder.image.setImageDrawable(null) }
    }

    private class Thumb(val image: ImageView) : RecyclerView.ViewHolder(image) { var job: Job? = null }
}
