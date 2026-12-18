package com.personal.pdfreader

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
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
import androidx.core.view.WindowCompat
import androidx.core.view.doOnLayout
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
    private lateinit var header: LinearLayout
    private var headerAction: ImageView? = null
    private lateinit var progressRow: LinearLayout
    private lateinit var cancel: MaterialButton
    private var camera: ScanCamera? = null
    private var cameraPreview: PreviewView? = null
    private var captureOutline: ScanOutline? = null
    private var captureModes: HorizontalScrollView? = null
    private val modeTabs = mutableMapOf<ScanMode, TextView>()
    private var mode = ScanMode.Document
    private var lastScanMode = ScanMode.Document
    private var permissionAttempted = false
    private var cameraReady = false
    private var auto = false
    private var paused = false
    private var torch = false
    private var hasTorch = false
    private var torchButton: ImageButton? = null
    private var autoButton: MaterialButton? = null
    private var batchButton: MaterialButton? = null
    private var taking = false
    private var review = false
    private var retake: String? = null
    private var selectedId: String? = null
    private var displayed: ScanDraft? = null
    private var captureCount: TextView? = null
    private var captureReview: View? = null
    private var captureThumb: ImageView? = null
    private var thumbnailJob: Job? = null
    private var shutter: ImageButton? = null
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
            model.import(if (retake != null) uris.take(1) else uris, mode.takeUnless { it == ScanMode.Qr } ?: lastScanMode, retake)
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
        findViewById<View>(R.id.scan_root).apply {
            setBackgroundColor(scanSurface)
            padForSystemBars()
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        model = ViewModelProvider(this)[ScanModel::class.java]
        stage = findViewById(R.id.scan_stage)
        title = findViewById(R.id.scan_title)
        header = findViewById(R.id.scan_header)
        title.setTextColor(scanInk)
        title.maxLines = 1
        title.ellipsize = TextUtils.TruncateAt.END
        findViewById<ImageButton>(R.id.scan_back).imageTintList = ColorStateList.valueOf(scanInk)
        progressRow = findViewById(R.id.scan_progress_row)
        cancel = action("Cancel operation") { model.cancel() }
        progressRow.addView(cancel)
        review = savedInstanceState?.getBoolean("review") ?: false
        permissionAttempted = savedInstanceState?.getBoolean("permission")
            ?: getPreferences(MODE_PRIVATE).getBoolean("requested_camera", false)
        pickerOpen = savedInstanceState?.getBoolean("picker") ?: false
        mode = savedInstanceState?.getString("mode")?.let(ScanMode::valueOf) ?: ScanMode.Document
        lastScanMode = savedInstanceState?.getString("lastScanMode")?.let(ScanMode::valueOf) ?: ScanMode.Document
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
                findViewById<TextView>(R.id.scan_progress_text).apply {
                    text = state.progress
                    setTextColor(scanInk)
                }
                cancel.visibility = if (state.cancellable) View.VISIBLE else View.GONE
                updateCaptureControls()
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
        outState.putString("lastScanMode", lastScanMode.name)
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
        cameraPreview?.previewStreamState?.removeObservers(this)
        cameraPreview = null
        captureOutline = null
        captureModes = null
        modeTabs.clear()
        camera?.close()
        camera = null
        shutter = null
        captureCount = null
        captureReview = null
        torchButton = null
        autoButton = null
        batchButton = null
        hasTorch = false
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

    private fun workspaceHeader(value: String, icon: Int? = null, description: String = "",
        rename: (() -> Unit)? = null, onAction: () -> Unit = {}) {
        title.text = value
        title.contentDescription = null
        title.setOnClickListener(if (rename == null) null else View.OnClickListener { rename() })
        title.isClickable = rename != null
        headerAction?.let(header::removeView)
        headerAction = icon?.let { scanIcon(it, description, onAction).also(header::addView) }
    }

    private fun showCapture() {
        val draft = displayed ?: return
        clearStage()
        review = false
        workspaceHeader(if (retake != null) "Retake page" else getString(R.string.scan_pdf),
            if (retake == null) R.drawable.ic_scan else null,
            if (mode == ScanMode.Qr) "Back to document scan" else "QR reader") {
            if (idle()) selectCaptureMode(if (mode == ScanMode.Qr) lastScanMode else ScanMode.Qr)
        }
        val content = column().apply { setBackgroundColor(scanSurface) }
        stage.addView(content, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val previewBox = FrameLayout(this).apply { setBackgroundColor(scanPanel) }
        content.addView(previewBox, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        val preview = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        cameraPreview = preview
        val outline = ScanOutline(this).apply { mode = this@ScanActivity.mode }
        captureOutline = outline
        previewBox.addView(preview, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        previewBox.addView(outline, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        preview.setOnClickListener {
            val x = preview.width / 2f
            val y = preview.height / 2f
            if (cameraReady && camera?.focus(x, y) == true) outline.focusAt(x, y)
        }
        attachPreviewFocus(preview, outline)
        val sessionControls = row()
        previewBox.addView(sessionControls, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.END)
            .apply { setMargins(dp(8), dp(8), dp(8), 0) })
        autoButton = scanAction("Auto off") { setAutoCapture(!auto) }.also(sessionControls::addView)
        batchButton = scanAction("Pause") { setBatchPaused(!paused) }.also(sessionControls::addView)
        val cameraMessage = scanText("Starting camera…", 15f).apply {
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        previewBox.addView(cameraMessage, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))

        modeGuide = scanText("", 12f, scanInk).apply {
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = rounded(0xe6183027.toInt(), 12)
            maxWidth = dp(370)
        }.also {
            previewBox.addView(it, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                setMargins(dp(12), 0, dp(12), dp(12))
            })
        }

        val modes = row().apply { setPadding(dp(8), dp(4), dp(8), dp(4)) }
        val modeStrip = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            addView(modes, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        captureModes = modeStrip
        content.addView(modeStrip)
        val primary = row().apply { setPadding(dp(6), 0, dp(6), dp(6)) }
        content.addView(primary)
        val import = scanIcon(R.drawable.ic_scan_import, "Import from device") { showCaptureImport() }
        addScanCell(primary, import)
        val settings = scanIcon(R.drawable.ic_scan_settings, "Capture settings") {
            showCaptureSettings()
        }
        addScanCell(primary, settings)
        val button = ImageButton(this).apply {
            setPadding(0, 0, 0, 0)
            layoutParams = FrameLayout.LayoutParams(dp(60), dp(60))
            contentDescription = if (mode == ScanMode.Qr) "Read QR" else "Capture page"
            background = scanTouch(scanAccent, 30, scanInk)
            if (mode == ScanMode.Qr) {
                setImageResource(R.drawable.ic_scan)
                imageTintList = ColorStateList.valueOf(scanSurface)
            }
            isEnabled = false
            setOnClickListener { shoot() }
        }
        shutter = button
        addScanCell(primary, button)
        val light = scanIcon(R.drawable.ic_scan_light, "Turn torch on") {
            if (idle() && hasTorch) {
                torch = !torch
                camera?.torch(torch)
                updateCaptureControls()
            }
        }
        torchButton = light
        addScanCell(primary, light)
        val latest = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(53), dp(58))
            setOnClickListener {
                if (idle()) {
                    selectedId = displayed?.pages?.lastOrNull()?.id
                    showReview()
                }
            }
        }
        captureReview = latest
        captureThumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background = rounded(scanPanel, 9, scanMuted)
            clipToOutline = true
            setImageResource(R.drawable.ic_scan_pages)
        }.also { latest.addView(it, FrameLayout.LayoutParams(dp(44), dp(51), Gravity.TOP or Gravity.START)) }
        captureCount = scanText("", 11f, scanSurface).apply {
            setPadding(dp(5), 0, dp(5), 0)
            background = rounded(scanAccent, 9)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }.also { latest.addView(it, FrameLayout.LayoutParams(WRAP_CONTENT, dp(19), Gravity.BOTTOM or Gravity.END)) }
        addScanCell(primary, latest)

        val modeChoices = listOf(ScanMode.Document, ScanMode.Book, ScanMode.Whiteboard, ScanMode.Receipt,
            ScanMode.Id, ScanMode.Business, ScanMode.Batch, ScanMode.Qr)
        modeChoices.forEach { choice ->
            val tab = scanText(choice.label, 13f).apply {
                setPadding(dp(13), 0, dp(13), 0)
                isEnabled = retake == null
                setOnClickListener { if (idle()) selectCaptureMode(choice) }
            }
            modeTabs[choice] = tab
            modes.addView(tab, LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)).apply { marginEnd = dp(6) })
        }
        updateCaptureMode()

        updateCapture(draft)
        updateCaptureControls()
        when {
            !packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) ->
                cameraMessage.text = "Camera unavailable. Use Import to add pages."
            !hasCameraPermission() -> {
                cameraMessage.text = "Camera access is off. Use Import or enable the camera in capture settings."
                if (!permissionAttempted) requestCamera()
            }
            else -> {
                preview.previewStreamState.observe(this) { stream ->
                    if (shutter !== button) return@observe
                    cameraReady = stream == PreviewView.StreamState.STREAMING
                    cameraMessage.visibility = if (cameraReady) View.GONE else View.VISIBLE
                    updateCaptureControls()
                }
                torch = false
                camera = ScanCamera(this, preview, outline, { ready, flash ->
                    hasTorch = ready && flash
                    if (!ready) cameraMessage.text = "Camera unavailable. Use Import to add pages."
                    updateCaptureControls()
                }, { message ->
                    taking = false
                    updateCaptureControls()
                    tell(message)
                }, ::shoot).also {
                    it.automatic = auto && !paused && mode != ScanMode.Qr
                    it.start()
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachPreviewFocus(preview: PreviewView, outline: ScanOutline) {
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent): Boolean = true
            override fun onSingleTapUp(event: MotionEvent): Boolean {
                if (cameraReady && camera?.focus(event.x, event.y) == true) outline.focusAt(event.x, event.y)
                return true
            }
        })
        preview.setOnTouchListener { _, event -> detector.onTouchEvent(event) }
    }

    private fun showCaptureImport() {
        if (!idle()) return
        if (retake != null) { pickImages(); return }
        choose("Import into scan", listOf("Images", "PDF as page images")) { choice ->
            if (choice == 0) pickImages()
            else AlertDialog.Builder(this).setTitle("Rasterize a PDF copy?")
                .setMessage("Importing as page images removes the copy’s searchable text, links and form fields. Use Open PDF and the existing editor to keep compatible PDF content.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Choose PDF") { _, _ ->
                    pickerOpen = true
                    launchPicker { importPdf.launch(arrayOf("application/pdf")) }
                }.show()
        }
    }

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun showCaptureSettings() {
        if (!idle()) return
        if (!hasCameraPermission() && packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            if (permissionAttempted && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                launchPicker { cameraSettings.launch(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null))) }
            } else requestCamera()
            return
        }
        AlertDialog.Builder(this).setTitle(mode.label).setMessage(mode.guidance)
            .setPositiveButton("Done", null).show()
    }

    private fun setAutoCapture(enabled: Boolean) {
        auto = enabled
        camera?.automatic = auto && !paused && mode != ScanMode.Qr
        updateCaptureControls()
    }

    private fun setBatchPaused(value: Boolean) {
        paused = value
        camera?.automatic = auto && !paused
        updateCaptureControls()
    }

    private fun selectCaptureMode(next: ScanMode) {
        if (mode == next) return
        if (next == ScanMode.Qr) lastScanMode = mode
        mode = next
        paused = false
        camera?.automatic = auto && mode != ScanMode.Qr
        camera?.resetStability()
        updateCaptureMode()
        updateCaptureControls()
    }

    private fun updateCaptureMode() {
        captureOutline?.mode = mode
        headerAction?.contentDescription = if (mode == ScanMode.Qr) "Back to scan" else "QR reader"
        shutter?.apply {
            contentDescription = if (mode == ScanMode.Qr) "Read QR" else "Capture page"
            setImageResource(if (mode == ScanMode.Qr) R.drawable.ic_scan else 0)
            imageTintList = ColorStateList.valueOf(scanSurface)
        }
        modeTabs.forEach { (choice, tab) ->
            tab.isSelected = choice == mode
            tab.setTextColor(if (tab.isSelected) scanSurface else scanInk)
            tab.background = scanTouch(if (tab.isSelected) scanAccent else scanPanel, 12)
        }
        val active = modeTabs[mode] ?: return
        val strip = captureModes ?: return
        strip.doOnLayout {
            if (active.left < strip.scrollX || active.right > strip.scrollX + strip.width) {
                strip.smoothScrollTo(active.left - dp(8), 0)
            }
        }
    }

    private fun updateCaptureControls() {
        shutter?.apply {
            isEnabled = cameraReady && !paused && idle()
            alpha = if (isEnabled) 1f else .48f
        }
        torchButton?.apply {
            isEnabled = hasTorch
            alpha = if (isEnabled) 1f else .40f
            imageTintList = ColorStateList.valueOf(if (torch) scanAccent else scanInk)
            contentDescription = if (torch) "Turn torch off" else "Turn torch on"
        }
        autoButton?.apply {
            visibility = if (cameraReady && mode != ScanMode.Qr) View.VISIBLE else View.GONE
            text = if (auto) "Auto on" else "Auto off"
            isSelected = auto
        }
        batchButton?.apply {
            visibility = if (cameraReady && mode == ScanMode.Batch) View.VISIBLE else View.GONE
            text = if (paused) "Resume" else "Pause"
        }
        val note = when {
            taking -> "Capturing… hold steady"
            !cameraReady -> null
            paused -> "Batch paused"
            mode == ScanMode.Qr -> "Align the QR code"
            mode == ScanMode.Id -> if (displayed?.pages.orEmpty().count { it.mode == ScanMode.Id } % 2 == 1)
                "Back of ID" else "Front of ID"
            auto -> "Hold steady for auto-capture"
            else -> null
        }
        modeGuide?.apply {
            visibility = if (note == null) View.GONE else View.VISIBLE
            text = note.orEmpty()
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
        captureReview?.apply {
            val count = resources.getQuantityString(R.plurals.scan_pages, draft.pages.size, draft.pages.size)
            contentDescription = "Review scan · $count"
            isEnabled = draft.pages.isNotEmpty()
            alpha = if (isEnabled) 1f else .45f
        }
        captureCount?.apply {
            text = draft.pages.size.toString()
            visibility = if (draft.pages.isEmpty()) View.GONE else View.VISIBLE
        }
        updateCaptureControls()
        val thumb = captureThumb ?: return
        thumbnailJob?.cancel()
        thumbnailJob = lifecycleScope.launch {
            val page = draft.pages.lastOrNull()
            val bitmap = page?.let { previewBitmap(it, 160) }
            if (bitmap == null) thumb.setImageResource(R.drawable.ic_scan_pages)
            else thumb.setImageBitmap(bitmap)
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
        updateCaptureControls()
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
        val page = draft.pages.firstOrNull { it.id == selectedId } ?: draft.pages.firstOrNull()
        selectedId = page?.id
        workspaceHeader(draft.name, R.drawable.ic_scan_settings, "Page actions",
            rename = {
                if (idle()) editText("PDF filename", draft.name) { name ->
                    if (name.isNotBlank()) model.update { it.copy(name = name.trim()) }
                }
            }) { if (idle() && page != null) pageMenu(draft, page) }
        title.contentDescription = "Rename scan · " + draft.name
        val content = column().apply { setPadding(dp(10), 0, dp(10), dp(8)) }
        stage.addView(content, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        if (page == null) {
            headerAction?.isEnabled = false
            content.addView(scanText("Add captures or import images to start a scan.", 16f),
                LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            content.addView(scanAction("Keep scanning", true) { showCapture() })
            return
        }

        val index = draft.pages.indexOf(page)
        val wide = resources.configuration.screenWidthDp >= 600 && resources.configuration.screenHeightDp < 600
        val pageArea: LinearLayout
        val toolsArea: LinearLayout
        if (wide) {
            content.orientation = LinearLayout.HORIZONTAL
            pageArea = column()
            toolsArea = column().apply { setPadding(dp(12), 0, 0, 0) }
            content.addView(pageArea, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            content.addView(toolsArea, LinearLayout.LayoutParams(dp(286), MATCH_PARENT))
        } else {
            pageArea = content
            toolsArea = content
        }
        fun select(at: Int) {
            if (idle() && at in draft.pages.indices && at != index) {
                selectedId = draft.pages[at].id
                showReview()
            }
        }
        val pageLabel = buildString {
            append("Page ").append(index + 1).append(" of ").append(draft.pages.size)
            if (page.side.isNotEmpty()) append(" · ").append(page.side)
        }
        val canvas = ScanCanvas(this).apply {
            contentDescription = pageLabel
            background = rounded(scanPanel, 16)
            clipToOutline = true
            onPageSwipe = { direction -> select(index + direction) }
        }
        reviewCanvas = canvas
        pageArea.addView(canvas, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        buildJob = lifecycleScope.launch { canvas.bitmap = previewBitmap(page, 1400) }
        val navigation = row().apply { setPadding(0, dp(4), 0, dp(4)) }
        fun arrow(next: Boolean) = scanIcon(R.drawable.ic_back, if (next) "Next page" else "Previous page") {
            select(index + if (next) 1 else -1)
        }.apply {
            if (next) scaleX = -1f
            isEnabled = if (next) index < draft.pages.lastIndex else index > 0
            alpha = if (isEnabled) 1f else .35f
        }
        navigation.addView(arrow(false))
        navigation.addView(scanText(pageLabel, 13f, scanMuted).apply {
            if (draft.pages.size > 1) {
                setOnClickListener {
                    if (idle()) choose("Go to page", draft.pages.mapIndexed { i, _ -> "Page " + (i + 1) }, ::select)
                }
            }
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        navigation.addView(arrow(true))
        pageArea.addView(navigation)
        val thumbs = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@ScanActivity, RecyclerView.HORIZONTAL, false)
            adapter = Thumbnails(draft.pages)
            scrollToPosition((index - 1).coerceAtLeast(0))
        }
        toolsArea.addView(thumbs, LinearLayout.LayoutParams(MATCH_PARENT, dp(73)))
        val tools = row().also { scrollRow(toolsArea, it) }
        fun tool(label: String, action: () -> Unit) {
            tools.addView(scanAction(label) { if (idle()) action() })
        }
        tool(if (page.needsCrop) "Check crop" else "Crop") { openEditor(page, ScanEditorTool.Crop) }
        tool("Filters") { openEditor(page, ScanEditorTool.Filters) }
        tool("Rotate") { openEditor(page, ScanEditorTool.Rotate) }
        tool("Adjust") { openEditor(page, ScanEditorTool.Adjust) }
        tool("Eraser") { openEditor(page, ScanEditorTool.Eraser) }
        tool("Markup") { openEditor(page, ScanEditorTool.Markup) }
        tool("Retake") { retakePage(page) }
        tool("Digitize") { digitize(draft) }
        if (page.text != null) tool("Edit text") { correctText(page) }
        if (draft.pages.any { it.text != null }) tool("Document assistant") { assistant(draft) }
        tool("More") { openEditor(page) }

        val actions = row()
        if (wide) toolsArea.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        toolsArea.addView(actions)
        actions.addView(scanAction("Keep scanning") { if (idle()) showCapture() },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.2f).apply { marginEnd = dp(6) })
        actions.addView(scanIcon(R.drawable.ic_share, "Share scan") { if (idle()) exportOptions(draft, true) },
            LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(6) })
        actions.addView(scanAction("Save PDF", true) { if (idle()) exportOptions(draft, false) },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    }

    private fun retakePage(page: ScanPage) {
        retake = page.id
        mode = page.mode.takeUnless { it == ScanMode.Qr } ?: ScanMode.Document
        showCapture()
    }

    private fun openEditor(page: ScanPage, tool: ScanEditorTool? = null) {
        clearStage()
        model.editingPage = page.id
        workspaceHeader("Edit page")
        editor = ScanEditor(this, page, model.store, tool, ::showReview) { edit, filterAll ->
            if (model.update { draft -> draft.copy(pages = draft.pages.map {
                    val next = when {
                        it.id == page.id -> edit
                        filterAll -> it.edit.copy(filter = edit.filter)
                        else -> it.edit
                    }
                    if (it.edit == next) it else it.copy(
                        edit = next, text = it.text.takeIf { _ -> it.edit.copy(size = next.size) == next },
                        needsCrop = it.needsCrop && it.edit.corners == next.corners)
                }) }) showReview()
        }
    }

    private fun pageMenu(draft: ScanDraft, page: ScanPage) {
        val index = draft.pages.indexOf(page)
        val options = mutableListOf<Pair<String, () -> Unit>>()
        if (index > 0) options.add("Move earlier" to { move(index, index - 1) })
        if (index < draft.pages.lastIndex) options.add("Move later" to { move(index, index + 1) })
        options.add("Retake in place" to { retakePage(page) })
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
                layoutParams = RecyclerView.LayoutParams(dp(62), dp(68)).apply { marginEnd = dp(7) }
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(5), dp(5), dp(5), dp(5))
                clipToOutline = true
            }
            return Thumb(view)
        }
        override fun onBindViewHolder(holder: Thumb, position: Int) {
            val page = pages[position]
            holder.job?.cancel()
            holder.image.setImageDrawable(null)
            holder.image.contentDescription = "Page ${position + 1} ${page.side}".trim()
            holder.image.isSelected = page.id == selectedId
            holder.image.background = rounded(scanPanel, 10,
                if (holder.image.isSelected) scanAccent else Color.TRANSPARENT)
            holder.image.setOnClickListener { if (idle()) { selectedId = page.id; showReview() } }
            holder.job = lifecycleScope.launch { holder.image.setImageBitmap(previewBitmap(page, 150)) }
        }
        override fun onViewRecycled(holder: Thumb) { holder.job?.cancel(); holder.image.setImageDrawable(null) }
    }

    private class Thumb(val image: ImageView) : RecyclerView.ViewHolder(image) { var job: Job? = null }
}
