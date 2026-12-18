package com.personal.pdfreader

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal enum class ScanMode(val label: String, val guidance: String) {
    Document("Document", "Fit all four page edges inside the preview."),
    Book("Book", "Capture the entire spread with the spine near the center."),
    Receipt("Receipt", "Center the receipt vertically and include both ends."),
    Whiteboard("Whiteboard", "Hold the camera level and include the edges of the board."),
    Id("ID Card", "Capture the front, then flip the card and capture the back."),
    Business("Business Card", "Include all the printed contact details."),
    Batch("Batch", "Change pages between captures. Pause anytime."),
    Qr("QR reader", "Center a QR code and tap Read QR.")
}

internal enum class ScanFilter(val label: String, val saturation: Float, val gain: Float, val offset: Float) {
    Original("Original Color", 1f, 1f, 0f),
    Auto("Auto Color", 1.12f, 1.18f, 9f),
    Light("Light Text", .25f, 1.43f, -22f),
    Gray("Grayscale", 0f, 1f, 0f),
    Board("Whiteboard", .55f, 1.6f, 15f)
}

internal enum class ScanSize { Original, A4, Letter }
internal enum class MarkKind { Ink, Rectangle, Oval, Text, Erase, Redact }

internal data class ScanMark(
    val kind: MarkKind, val points: List<Float>, val color: Int, val width: Float,
    val opacity: Int = 255, val text: String = ""
)

internal val fullScanQuad = listOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)

internal data class ScanEdit(
    val corners: List<Float> = fullScanQuad, val rotation: Int = 0,
    val filter: ScanFilter = ScanFilter.Original, val size: ScanSize = ScanSize.Original,
    val brightness: Int = 0, val contrast: Int = 0, val marks: List<ScanMark> = emptyList(),
    val shadowCleanup: Boolean = false, val bookCurve: Int = 0
)

internal data class ScanPage(
    val id: String, val source: String, val mode: ScanMode, val edit: ScanEdit,
    val side: String = "", val bookHalf: Int = -1, val needsCrop: Boolean = false,
    val text: List<ScanLine>? = null
)

internal data class ScanLine(val value: String, val left: Float, val top: Float,
    val right: Float, val bottom: Float, val confidence: Float)

internal object ScanImages {
    // ImageDecoder applies the original EXIF orientation for both imports and camera JPEGs.
    fun decode(file: File, limit: Int): Bitmap = ImageDecoder.decodeBitmap(
        ImageDecoder.createSource(file)
    ) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val longest = max(info.size.width, info.size.height)
        if (longest > limit) {
            decoder.setTargetSize(max(1, info.size.width * limit / longest),
                max(1, info.size.height * limit / longest))
        }
    }

    fun quad(bitmap: Bitmap): List<Float>? {
        val sample = Bitmap.createScaledBitmap(bitmap, 96, 96, true)
        try {
            val pixels = IntArray(96 * 96)
            sample.getPixels(pixels, 0, 96, 0, 0, 96, 96)
            return quad { x, y -> luminance(pixels[y * 96 + x]) }
        } finally {
            if (sample !== bitmap) sample.recycle()
        }
    }

    // Fit each side independently to high-contrast edge candidates along the page perimeter.
    fun quad(gray: (Int, Int) -> Int): List<Float>? {
        data class Line(val slope: Float, val intercept: Float) {
            fun at(value: Float) = intercept + slope * value
        }
        fun fit(vertical: Boolean, far: Boolean): Line? {
            val pairs = (20..76 step 4).mapNotNull { along ->
                val range = if (far) 56..94 else 1..39
                fun contrast(across: Int): Int = if (vertical) {
                    abs(gray(across + 1, along) - gray(across - 1, along))
                } else {
                    abs(gray(along, across + 1) - gray(along, across - 1))
                }
                val strongest = range.maxBy(::contrast)
                (along to strongest).takeIf { contrast(strongest) >= 25 }
            }
            if (pairs.size < 7) return null
            var best: List<Pair<Int, Int>> = emptyList()
            for ((x, y) in pairs) for ((x2, y2) in pairs) {
                if (x2 - x < 24) continue
                val slope = (y2 - y).toFloat() / (x2 - x)
                if (abs(slope) > .65f) continue
                val matches = pairs.filter { (a, b) -> abs(b - (y + slope * (a - x))) <= 2.5f }
                if (matches.size > best.size) best = matches
            }
            if (best.size < 7) return null
            val centerX = best.map { it.first }.average()
            val centerY = best.map { it.second }.average()
            val slope = best.sumOf { (it.first - centerX) * (it.second - centerY) } /
                best.sumOf { (it.first - centerX) * (it.first - centerX) }
            return Line(slope.toFloat(), (centerY - slope * centerX).toFloat())
        }
        val left = fit(true, false)
        val right = fit(true, true)
        val top = fit(false, false)
        val bottom = fit(false, true)
        if (listOf(left, right, top, bottom).count { it != null } < 3) return null
        fun point(v: Line, h: Line): List<Float> {
            val x = (v.intercept + v.slope * h.intercept) / (1 - v.slope * h.slope)
            return listOf((x / 95).coerceIn(0f, 1f), (h.at(x) / 95).coerceIn(0f, 1f))
        }
        val l = left ?: Line(0f, 0f)
        val r = right ?: Line(0f, 95f)
        val t = top ?: Line(0f, 0f)
        val b = bottom ?: Line(0f, 95f)
        val corners = point(l, t) + point(r, t) + point(r, b) + point(l, b)
        return corners.takeIf(::validQuad)
    }

    fun validQuad(corners: List<Float>): Boolean = (0..3).all { i ->
        val a = i * 2
        val b = ((i + 1) % 4) * 2
        val c = ((i + 2) % 4) * 2
        (corners[b] - corners[a]) * (corners[c + 1] - corners[b + 1]) -
            (corners[b + 1] - corners[a + 1]) * (corners[c] - corners[b]) > .004f
    }

    fun spine(bitmap: Bitmap): Float {
        val sample = Bitmap.createScaledBitmap(bitmap, 100, 64, true)
        try {
            fun darkness(x: Int) = (5..58).sumOf { luminance(sample.getPixel(x, it)) }
            val center = (36..64).minBy { darkness(it) + abs(it - 50) * 22 }
            return center / 99f
        } finally {
            if (sample !== bitmap) sample.recycle()
        }
    }

    fun halves(quad: List<Float>, top: Float, bottom: Float): Pair<List<Float>, List<Float>> {
        val upper = (0..1).map { quad[it] + (quad[it + 2] - quad[it]) * top }
        val lower = (0..1).map { quad[it + 6] + (quad[it + 4] - quad[it + 6]) * bottom }
        return (quad.take(2) + upper + lower + quad.takeLast(2)) to
            (upper + quad.subList(2, 6) + lower)
    }

    fun render(file: File, edit: ScanEdit, limit: Int): Bitmap {
        val original = decode(file, limit)
        val corners = edit.corners.mapIndexed { i, v ->
            v * if (i % 2 == 0) original.width else original.height
        }.toFloatArray()
        fun distance(a: Int, b: Int) =
            hypot(corners[a] - corners[b], corners[a + 1] - corners[b + 1])
        val width = max(distance(0, 2), distance(4, 6)).roundToInt().coerceIn(1, limit)
        val height = max(distance(0, 6), distance(2, 4)).roundToInt().coerceIn(1, limit)
        val rotated = edit.rotation % 180 != 0
        val output = try {
            Bitmap.createBitmap(if (rotated) height else width, if (rotated) width else height, Bitmap.Config.ARGB_8888)
        } catch (error: Throwable) {
            original.recycle()
            throw error
        }
        try {
            val canvas = Canvas(output)
            canvas.drawColor(Color.WHITE)
            val target = floatArrayOf(0f, 0f, width.toFloat(), 0f, width.toFloat(), height.toFloat(), 0f, height.toFloat())
            val warp = Matrix()
            check(warp.setPolyToPoly(corners, 0, target, 0, 4)) { "Adjust the crop corners and try again." }
            val rotation = Matrix().apply { setRotate(edit.rotation.toFloat()) }
            val bounds = RectF(0f, 0f, width.toFloat(), height.toFloat())
            rotation.mapRect(bounds)
            rotation.postTranslate(-bounds.left, -bounds.top)
            warp.postConcat(rotation)
            val gain = edit.filter.gain * (1f + edit.contrast / 125f)
            val offset = 128 * (1 - gain) + edit.filter.offset + edit.brightness
            val colors = ColorMatrix().apply {
                setSaturation(edit.filter.saturation)
                postConcat(ColorMatrix(floatArrayOf(
                    gain, 0f, 0f, 0f, offset, 0f, gain, 0f, 0f, offset,
                    0f, 0f, gain, 0f, offset, 0f, 0f, 0f, 1f, 0f
                )))
            }
            canvas.drawBitmap(original, warp, Paint(Paint.FILTER_BITMAP_FLAG).apply {
                colorFilter = ColorMatrixColorFilter(colors)
            })
            if (edit.bookCurve != 0) flattenBook(output, edit.bookCurve, edit.rotation)
            if (edit.shadowCleanup) flattenLighting(output)
            if (edit.filter == ScanFilter.Light || edit.filter == ScanFilter.Board) sharpen(output)
            edit.marks.filter { it.kind != MarkKind.Redact }.forEach { drawMark(canvas, output, it) }
            edit.marks.filter { it.kind == MarkKind.Redact }.forEach { drawMark(canvas, output, it) }
            return output
        } catch (error: Throwable) {
            output.recycle()
            throw error
        } finally {
            original.recycle()
        }
    }

    // Undo foreshortening near a cylindrical spine, without extending the captured page.
    private fun flattenBook(bitmap: Bitmap, correction: Int, rotation: Int) {
        val vertical = rotation % 180 != 0
        val length = if (vertical) bitmap.height else bitmap.width
        if (length < 2) return
        val passes = if (vertical) bitmap.width else bitmap.height
        val source = IntArray(length)
        val result = IntArray(length)
        val position = FloatArray(length)
        val strength = abs(correction) / 100f * .72f
        val far = (correction > 0) != (rotation >= 180)
        for (i in 0 until length) {
            val progress = i.toFloat() / (length - 1)
            val fromSpine = if (far) 1f - progress else progress
            val mapped = fromSpine - strength * fromSpine * (1 - fromSpine)
            position[i] = (if (far) 1f - mapped else mapped) * (length - 1)
        }
        fun blend(a: Int, b: Int, t: Float) = (a + (b - a) * t).roundToInt()
        for (at in 0 until passes) {
            val x = if (vertical) at else 0
            val y = if (vertical) 0 else at
            val width = if (vertical) 1 else length
            val height = if (vertical) length else 1
            bitmap.getPixels(source, 0, width, x, y, width, height)
            for (i in result.indices) {
                val index = position[i].toInt().coerceIn(0, length - 1)
                val fraction = (position[i] - index).coerceIn(0f, 1f)
                val a = source[index]
                val b = source[min(index + 1, length - 1)]
                result[i] = Color.rgb(blend(Color.red(a), Color.red(b), fraction),
                    blend(Color.green(a), Color.green(b), fraction), blend(Color.blue(a), Color.blue(b), fraction))
            }
            bitmap.setPixels(result, 0, width, x, y, width, height)
        }
    }

    // Estimate local paper brightness from the upper part of each tile's luminance distribution.
    // Never synthesize details in clipped highlights or patches without a plausible background.
    private fun flattenLighting(bitmap: Bitmap) {
        val tiles = 12
        val paper = Array(tiles) { IntArray(tiles) }
        for (row in 0 until tiles) for (column in 0 until tiles) {
            val values = IntArray(64) { i ->
                val x = ((column * 8 + i % 8) * bitmap.width / (tiles * 8)).coerceAtMost(bitmap.width - 1)
                val y = ((row * 8 + i / 8) * bitmap.height / (tiles * 8)).coerceAtMost(bitmap.height - 1)
                luminance(bitmap.getPixel(x, y))
            }
            values.sort()
            paper[row][column] = values[56].coerceIn(125, 249)
        }
        val rowPixels = IntArray(bitmap.width)
        val x1 = IntArray(bitmap.width)
        val fractions = FloatArray(bitmap.width)
        for (x in rowPixels.indices) {
            val position = (x.toFloat() * tiles / bitmap.width - .5f).coerceIn(0f, tiles - 1.001f)
            x1[x] = position.toInt()
            fractions[x] = position - x1[x]
        }
        for (y in 0 until bitmap.height) {
            val yp = (y.toFloat() * tiles / bitmap.height - .5f).coerceIn(0f, tiles - 1.001f)
            val y1 = yp.toInt()
            val fy = yp - y1
            bitmap.getPixels(rowPixels, 0, bitmap.width, 0, y, bitmap.width, 1)
            for (x in rowPixels.indices) {
                val i = x1[x]
                val fx = fractions[x]
                val upper = paper[y1][i] * (1 - fx) + paper[y1][i + 1] * fx
                val lower = paper[y1 + 1][i] * (1 - fx) + paper[y1 + 1][i + 1] * fx
                val gain = (245f / (upper * (1 - fy) + lower * fy)).coerceIn(1f, 1.5f)
                val pixel = rowPixels[x]
                rowPixels[x] = Color.rgb((Color.red(pixel) * gain).toInt().coerceAtMost(255),
                    (Color.green(pixel) * gain).toInt().coerceAtMost(255),
                    (Color.blue(pixel) * gain).toInt().coerceAtMost(255))
            }
            bitmap.setPixels(rowPixels, 0, bitmap.width, 0, y, bitmap.width, 1)
        }
    }

    private fun sharpen(bitmap: Bitmap) {
        if (bitmap.height < 3 || bitmap.width < 3) return
        var above = IntArray(bitmap.width)
        var center = IntArray(bitmap.width)
        var below = IntArray(bitmap.width)
        val output = IntArray(bitmap.width)
        bitmap.getPixels(above, 0, bitmap.width, 0, 0, bitmap.width, 1)
        bitmap.getPixels(center, 0, bitmap.width, 0, 1, bitmap.width, 1)
        for (y in 1 until bitmap.height - 1) {
            bitmap.getPixels(below, 0, bitmap.width, 0, y + 1, bitmap.width, 1)
            center.copyInto(output)
            for (x in 1 until bitmap.width - 1) {
                val source = center[x]
                val difference = luminance(source) * 4 - luminance(above[x]) - luminance(below[x]) -
                    luminance(center[x - 1]) - luminance(center[x + 1])
                val amount = (difference / 11).coerceIn(-22, 22)
                output[x] = Color.rgb((Color.red(source) + amount).coerceIn(0, 255),
                    (Color.green(source) + amount).coerceIn(0, 255), (Color.blue(source) + amount).coerceIn(0, 255))
            }
            bitmap.setPixels(output, 0, bitmap.width, 0, y, bitmap.width, 1)
            val spare = above
            above = center
            center = below
            below = spare
        }
    }

    private fun drawMark(canvas: Canvas, bitmap: Bitmap, mark: ScanMark) {
        val points = mark.points.chunked(2).map { (x, y) -> x * bitmap.width to y * bitmap.height }
        val start = points.first()
        val end = points.last()
        val brush = mark.width * min(bitmap.width, bitmap.height)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = mark.color
            alpha = mark.opacity
            strokeWidth = brush
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            style = Paint.Style.STROKE
        }
        val box = RectF(min(start.first, end.first), min(start.second, end.second),
            max(start.first, end.first), max(start.second, end.second))
        when (mark.kind) {
            MarkKind.Rectangle -> canvas.drawRect(box, paint)
            MarkKind.Oval -> canvas.drawOval(box, paint)
            MarkKind.Redact -> {
                paint.style = Paint.Style.FILL
                paint.color = Color.BLACK
                paint.isAntiAlias = false
                canvas.drawRect(box.left.toInt().toFloat(), box.top.toInt().toFloat(),
                    kotlin.math.ceil(box.right), kotlin.math.ceil(box.bottom), paint)
            }
            MarkKind.Text -> {
                paint.style = Paint.Style.FILL
                paint.textSize = max(brush * 4, bitmap.width * .025f)
                mark.text.lineSequence().forEachIndexed { i, line ->
                    canvas.drawText(line, start.first, start.second + paint.textSize * (1 + i * 1.15f), paint)
                }
            }
            MarkKind.Erase -> {
                paint.style = Paint.Style.FILL
                points.forEach { (x, y) ->
                    val radius = max(2f, brush / 2)
                    val samples = (0..7).map { i ->
                        val angle = i * Math.PI / 4
                        val sx = (x + kotlin.math.cos(angle) * radius * 1.4).toInt().coerceIn(0, bitmap.width - 1)
                        val sy = (y + kotlin.math.sin(angle) * radius * 1.4).toInt().coerceIn(0, bitmap.height - 1)
                        bitmap.getPixel(sx, sy)
                    }.sortedBy(::luminance)
                    paint.color = samples[4]
                    canvas.drawCircle(x, y, radius, paint)
                }
            }
            MarkKind.Ink -> {
                val path = Path().apply {
                    moveTo(start.first, start.second)
                    points.drop(1).forEach { lineTo(it.first, it.second) }
                }
                if (points.size == 1) canvas.drawPoint(start.first, start.second, paint)
                else canvas.drawPath(path, paint)
            }
        }
    }

    private fun luminance(color: Int) =
        (Color.red(color) * 3 + Color.green(color) * 6 + Color.blue(color)) / 10
}
