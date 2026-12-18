package com.personal.pdfreader

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.doOnLayout
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs

internal class ScanCamera(
    private val activity: AppCompatActivity,
    private val preview: PreviewView,
    private val outline: ScanOutline,
    private val ready: (Boolean, Boolean) -> Unit,
    private val error: (String) -> Unit,
    private val autoShutter: () -> Unit
) {
    private val main = ContextCompat.getMainExecutor(activity)
    private val worker = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var capture: ImageCapture? = null
    private var analysis: ImageAnalysis? = null
    private var cameraPreview: Preview? = null
    private var closed = false
    private var prior: IntArray? = null
    private var lastShot: IntArray? = null
    private var steadySince = 0L
    private var lastFrame = 0L
    @Volatile var automatic = false
    @Volatile private var signature: IntArray? = null
    @Volatile private var taking = false

    fun start() {
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            if (closed) return@addListener
            preview.doOnLayout {
                if (closed) return@doOnLayout
                try {
                    val process = future.get()
                    provider = process
                    val live = Preview.Builder().build().also {
                        it.surfaceProvider = preview.surfaceProvider
                        cameraPreview = it
                    }
                    val still = ImageCapture.Builder()
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                        .setTargetRotation(preview.display.rotation).build().also { capture = it }
                    val frames = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageRotationEnabled(true)
                        .setTargetRotation(preview.display.rotation)
                        .build().also { it.setAnalyzer(worker, ::analyze); analysis = it }
                    val group = UseCaseGroup.Builder().addUseCase(live).addUseCase(still).addUseCase(frames)
                    preview.viewPort?.let(group::setViewPort)
                    val selector = if (process.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                        CameraSelector.DEFAULT_BACK_CAMERA
                    } else CameraSelector.DEFAULT_FRONT_CAMERA
                    val bound = process.bindToLifecycle(activity, selector, group.build())
                    camera = bound
                    outline.mirror = selector == CameraSelector.DEFAULT_FRONT_CAMERA
                    ready(true, bound.cameraInfo.hasFlashUnit())
                } catch (_: Exception) {
                    ready(false, false)
                    error("Camera unavailable. Import images from your device.")
                }
            }
        }, main)
    }

    fun torch(on: Boolean) { camera?.cameraControl?.enableTorch(on) }

    fun resetStability() {
        worker.execute { prior = null; steadySince = SystemClock.elapsedRealtime() }
    }

    fun focus(x: Float, y: Float): Boolean {
        val active = camera ?: return false
        val point = preview.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point).build()
        if (!active.cameraInfo.isFocusMeteringSupported(action)) return false
        active.cameraControl.startFocusAndMetering(action)
        return true
    }

    fun shoot(receive: (File) -> Unit): Boolean {
        if (taking || closed) return false
        val capture = capture ?: return false
        val file = try { File.createTempFile("scan-capture-", ".jpg", activity.cacheDir) }
        catch (_: Exception) {
            error("Could not create a capture file. Check free space.")
            return false
        }
        taking = true
        val shot = signature
        capture.takePicture(ImageCapture.OutputFileOptions.Builder(file).build(), main,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    taking = false
                    if (closed) file.delete() else {
                        if (shot != null) worker.execute { lastShot = shot; steadySince = 0L }
                        receive(file)
                    }
                }
                override fun onError(exception: ImageCaptureException) {
                    taking = false
                    file.delete()
                    if (!closed) error("Capture failed. Try again or import an image.")
                }
            })
        return true
    }

    private fun analyze(image: ImageProxy) {
        try {
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrame < 140) return
            lastFrame = now
            val plane = image.planes.first()
            val rect = Rect(image.cropRect)
            val buffer = plane.buffer
            fun gray(x: Int, y: Int): Int {
                val sx = rect.left + x * (rect.width() - 1) / 95
                val sy = rect.top + y * (rect.height() - 1) / 95
                return buffer.get(sy * plane.rowStride + sx * plane.pixelStride).toInt() and 255
            }
            val quad = ScanImages.quad(::gray)
            val values = IntArray(144) { i -> gray((i % 12) * 8 + 3, (i / 12) * 8 + 3) }
            signature = values
            fun difference(other: IntArray?) =
                other?.let { values.indices.sumOf { i -> abs(values[i] - it[i]) } / values.size } ?: 255
            if (quad == null || difference(prior) > 5) steadySince = now
            prior = values
            val trigger = automatic && !taking && quad != null && now - steadySince > 850 &&
                difference(lastShot) > 10
            if (trigger) steadySince = now
            main.execute {
                if (!closed) {
                    outline.corners = quad
                    if (trigger && automatic) autoShutter()
                }
            }
        } finally {
            image.close()
        }
    }

    fun close() {
        closed = true
        analysis?.clearAnalyzer()
        val uses = listOfNotNull(cameraPreview, capture, analysis).toTypedArray()
        if (uses.isNotEmpty()) provider?.unbind(*uses)
        worker.shutdown()
    }
}

internal class ScanOutline(context: android.content.Context) : View(context) {
    var corners: List<Float>? = null
        set(value) { field = value; invalidate() }
    var mode = ScanMode.Document
        set(value) { field = value; invalidate() }
    var mirror = false
    private val boundary = Path()
    private var focusX = 0f
    private var focusY = 0f
    private var showFocus = false
    private val clearFocus = Runnable { showFocus = false; invalidate() }
    private val density = resources.displayMetrics.density
    private val guide = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density * 2
    }

    fun focusAt(x: Float, y: Float) {
        focusX = x
        focusY = y
        showFocus = true
        removeCallbacks(clearFocus)
        postDelayed(clearFocus, 900)
        invalidate()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(clearFocus)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val ratio = when (mode) {
            ScanMode.Receipt -> .42f
            ScanMode.Book, ScanMode.Whiteboard -> 1.55f
            ScanMode.Id, ScanMode.Business -> 1.6f
            ScanMode.Qr -> 1f
            else -> .77f
        }
        val points = corners.takeUnless { mode == ScanMode.Qr }
        guide.style = Paint.Style.STROKE
        if (points == null) {
            val frameWidth = minOf(w * .83f, h * .75f * ratio)
            val frameHeight = frameWidth / ratio
            guide.color = Color.WHITE
            canvas.drawRoundRect(RectF((w - frameWidth) / 2, (h - frameHeight) / 2,
                (w + frameWidth) / 2, (h + frameHeight) / 2), 12f, 12f, guide)
            if (mode == ScanMode.Book) canvas.drawLine(w / 2, (h - frameHeight) / 2,
                w / 2, (h + frameHeight) / 2, guide)
        }
        if (points != null) {
            fun x(i: Int) = (if (mirror) 1 - points[i] else points[i]) * w
            boundary.reset()
            boundary.moveTo(x(0), points[1] * h)
            for (i in 2..6 step 2) boundary.lineTo(x(i), points[i + 1] * h)
            boundary.close()
            guide.color = scanAccent
            canvas.drawPath(boundary, guide)
            guide.style = Paint.Style.FILL
            for (i in 0..6 step 2) {
                val cx = x(i).coerceIn(0f, w)
                val cy = (points[i + 1] * h).coerceIn(0f, h)
                guide.color = scanInk
                canvas.drawCircle(cx, cy, 6f * density, guide)
                guide.color = scanSurface
                canvas.drawCircle(cx, cy, 4f * density, guide)
            }
        }
        if (showFocus) {
            guide.style = Paint.Style.STROKE
            guide.color = scanInk
            val radius = 18 * density
            canvas.drawRoundRect(focusX - radius, focusY - radius, focusX + radius, focusY + radius, 5f, 5f, guide)
        }
    }
}
