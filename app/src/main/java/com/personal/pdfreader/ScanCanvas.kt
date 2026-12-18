package com.personal.pdfreader

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot

internal class ScanCanvas(context: Context) : View(context) {
    var bitmap: Bitmap? = null
        set(value) { if (field !== value) field?.recycle(); field = value; invalidate() }
    var corners: List<Float>? = null
        set(value) { field = value; invalidate() }
    var guides: List<Float>? = null
        set(value) { field = value; invalidate() }
    var tool: MarkKind? = null
    var eyedropper: ((Int) -> Unit)? = null
    var onGeometry: ((List<Float>) -> Unit)? = null
    var onMark: ((List<Float>) -> Unit)? = null
    var onPageSwipe: ((Int) -> Unit)? = null
    var eraseSize = .012f
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var handle = -1
    private var pinching = false
    private var stroke = mutableListOf<Float>()
    private val area = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val density = resources.displayMetrics.density
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val next = (zoom * detector.scaleFactor).coerceIn(1f, 6f)
            val ratio = next / zoom
            panX = (panX + width / 2f - detector.focusX) * ratio - width / 2f + detector.focusX
            panY = (panY + height / 2f - detector.focusY) * ratio - height / 2f + detector.focusY
            zoom = next
            if (zoom == 1f) { panX = 0f; panY = 0f }
            invalidate()
            return true
        }
    })

    fun resetViewport() { zoom = 1f; panX = 0f; panY = 0f; invalidate() }

    override fun onDraw(canvas: Canvas) {
        val image = bitmap ?: return
        val gutter = if (corners == null && guides == null) 0f else 9f * density
        val fit = minOf((width - gutter * 2).coerceAtLeast(1f) / image.width,
            (height - gutter * 2).coerceAtLeast(1f) / image.height)
        val w = image.width * fit * zoom
        val h = image.height * fit * zoom
        val x = (width - w) / 2 + panX
        val y = (height - h) / 2 + panY
        area.set(x, y, x + w, y + h)
        paint.alpha = 255
        canvas.drawBitmap(image, null, area, paint)
        val points = corners ?: guides
        if (points != null) {
            val path = path(points)
            if (corners != null) path.close()
            paint.color = 0xffceebba.toInt()
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2 * density
            canvas.drawPath(path, paint)
            paint.style = Paint.Style.FILL
            points.chunked(2).forEach { (px, py) -> canvas.drawCircle(x + px * w, y + py * h, 7 * density, paint) }
        }
        if (stroke.isNotEmpty()) {
            paint.color = if (tool == MarkKind.Redact) Color.BLACK else 0xffceebba.toInt()
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3 * density
            val x1 = x + stroke.first() * w
            val y1 = y + stroke[1] * h
            val x2 = x + stroke[stroke.size - 2] * w
            val y2 = y + stroke.last() * h
            val rect = RectF(minOf(x1, x2), minOf(y1, y2), maxOf(x1, x2), maxOf(y1, y2))
            when (tool) {
                MarkKind.Rectangle, MarkKind.Redact -> canvas.drawRect(rect, paint)
                MarkKind.Oval -> canvas.drawOval(rect, paint)
                MarkKind.Erase -> {
                    paint.color = scanAccent
                    paint.alpha = 175
                    paint.strokeWidth = (eraseSize * minOf(w, h)).coerceAtLeast(3 * density)
                    paint.strokeCap = Paint.Cap.ROUND
                    paint.strokeJoin = Paint.Join.ROUND
                    canvas.drawPath(path(stroke), paint)
                    paint.alpha = 255
                }
                else -> canvas.drawPath(path(stroke), paint)
            }
            paint.style = Paint.Style.FILL
        }
    }

    private fun path(points: List<Float>) = Path().apply {
        points.chunked(2).forEachIndexed { i, (x, y) ->
            val px = area.left + x * area.width()
            val py = area.top + y * area.height()
            if (i == 0) moveTo(px, py) else lineTo(px, py)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val image = bitmap ?: return false
        if (area.isEmpty) return false
        pinch.onTouchEvent(event)
        val x = ((event.x - area.left) / area.width()).coerceIn(0f, 1f)
        val y = ((event.y - area.top) / area.height()).coerceIn(0f, 1f)
        val geometry = corners ?: guides
        if (event.pointerCount > 1) {
            pinching = true
            handle = -1
            stroke.clear()
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pinching = false
                lastX = event.x
                lastY = event.y
                downX = event.x
                downY = event.y
                handle = geometry?.indices?.step(2)?.minByOrNull {
                    hypot((geometry[it] - x) * area.width(), (geometry[it + 1] - y) * area.height())
                }?.takeIf {
                    hypot((geometry[it] - x) * area.width(), (geometry[it + 1] - y) * area.height()) < 38 * density
                } ?: -1
                if (tool != null && area.contains(event.x, event.y)) stroke = mutableListOf(x, y)
            }
            MotionEvent.ACTION_MOVE -> if (!pinching) {
                if (handle >= 0 && geometry != null) {
                    val moved = geometry.toMutableList()
                    moved[handle] = x
                    moved[handle + 1] = y
                    if (corners != null) corners = moved else guides = moved
                } else if (stroke.isNotEmpty()) {
                    if (stroke.size < 6000) { stroke.add(x); stroke.add(y) }
                } else if (zoom > 1f && eyedropper == null) {
                    panX = (panX + event.x - lastX).coerceIn(-area.width() / 2, area.width() / 2)
                    panY = (panY + event.y - lastY).coerceIn(-area.height() / 2, area.height() / 2)
                }
                lastX = event.x
                lastY = event.y
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                val dx = event.x - downX
                val dy = event.y - downY
                if (!pinching && zoom == 1f && tool == null && geometry == null && eyedropper == null &&
                    abs(dx) > 44 * density && abs(dx) > abs(dy) * 1.5f) {
                    onPageSwipe?.invoke(if (dx < 0) 1 else -1)
                }
                if (!pinching && handle >= 0 && geometry != null) onGeometry?.invoke(geometry)
                if (!pinching && stroke.isNotEmpty()) onMark?.invoke(stroke.toList())
                if (!pinching && area.contains(event.x, event.y)) eyedropper?.invoke(image.getPixel(
                    (x * image.width).toInt().coerceAtMost(image.width - 1),
                    (y * image.height).toInt().coerceAtMost(image.height - 1)))
                stroke.clear()
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> { stroke.clear(); invalidate() }
        }
        return true
    }
}
