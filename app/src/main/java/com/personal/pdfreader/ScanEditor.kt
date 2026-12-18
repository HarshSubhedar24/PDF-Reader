package com.personal.pdfreader

import android.graphics.Color
import android.content.res.ColorStateList
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

internal class ScanEditor(
    private val activity: ScanActivity,
    private val page: ScanPage,
    private val store: ScanStore,
    private val exit: () -> Unit,
    private val apply: (ScanEdit) -> Unit
) {
    private var edit = activity.model.pendingEdit ?: page.edit
    private val undo = ArrayDeque<ScanEdit>()
    private val redo = ArrayDeque<ScanEdit>()
    private val canvas = ScanCanvas(activity).apply {
        setBackgroundColor(0xff102b25.toInt())
        contentDescription = "Page preview. Pinch to zoom and drag to pan."
    }
    private val hint = activity.label("")
    private val panel = activity.column()
    private val undoButton = activity.action("Undo") {
        undo.removeLastOrNull()?.let { previous -> redo.addLast(edit); set(previous) }
    }
    private val redoButton = activity.action("Redo") {
        redo.removeLastOrNull()?.let { next -> undo.addLast(edit); set(next) }
    }
    private val originalButton = activity.action("Original") {
        val showOriginal = !original
        normal()
        original = showOriginal
        text = if (original) "Edited" else "Original"
        render()
    }
    private var renderer: Job? = null
    private val previewWorker = Dispatchers.IO.limitedParallelism(1)
    private var original = false
    private var crop = false
    private var adjustmentPreview: ScanEdit? = null
    private var markColor = Color.rgb(26, 91, 69)
    private var markWidth = .012f
    private var opacity = 255

    init {
        val body = activity.column().apply { setPadding(activity.dp(12), 0, activity.dp(12), activity.dp(6)) }
        activity.stage.addView(body, FrameLayout.LayoutParams(-1, -1))
        body.addView(hint)
        body.addView(canvas, LinearLayout.LayoutParams(-1, 0, 1f))
        body.addView(panel)
        val tools = activity.row()
        activity.scrollRow(body, tools)
        tools.addView(activity.action("Crop") { enterCrop() })
        if (page.bookHalf >= 0) tools.addView(activity.action("Flatten book") { bookCurve() })
        tools.addView(activity.action("Rotate") {
            if (allowGeometry()) {
                normal()
                change(edit.copy(rotation = (edit.rotation + 90) % 360))
            }
        })
        tools.addView(activity.action("Page size") {
            activity.choose("Fit to page", ScanSize.entries.map { it.name }) {
                change(edit.copy(size = ScanSize.entries[it]))
                activity.tell("Page size set to ${edit.size.name}. The scan will fit without clipping.")
            }
        })
        tools.addView(activity.action("Filters") { filters() })
        tools.addView(activity.action("Adjust") { adjustments() })
        tools.addView(activity.action(if (edit.shadowCleanup) "Shadows on" else "Shadows off") {
            normal()
            change(edit.copy(shadowCleanup = !edit.shadowCleanup))
            text = if (edit.shadowCleanup) "Shadows on" else "Shadows off"
            this@ScanEditor.hint.text = "Shadow correction · Compare with Original before applying."
        })
        tools.addView(activity.action("Markup") { markup() })
        val controls = activity.row()
        activity.scrollRow(body, controls)
        controls.addView(originalButton)
        controls.addView(undoButton)
        controls.addView(redoButton)
        controls.addView(activity.action("Cancel") { cancel() })
        controls.addView(activity.action("Apply") {
            if (crop) {
                val corners = canvas.corners ?: edit.corners
                if (!ScanImages.validQuad(corners)) {
                    activity.tell("Move the corners into a four-sided outline.")
                    return@action
                }
                change(edit.copy(corners = corners))
            }
            apply(adjustmentPreview ?: edit)
        })
        set(edit)
    }

    fun close() { renderer?.cancel(); canvas.bitmap = null }

    fun cancel() {
        if (edit == page.edit) exit()
        else AlertDialog.Builder(activity).setTitle("Discard page changes?")
            .setNegativeButton("Keep editing", null).setPositiveButton("Discard") { _, _ -> exit() }.show()
    }

    private fun allowGeometry(): Boolean {
        if (edit.marks.isEmpty()) return true
        AlertDialog.Builder(activity).setTitle("Change page geometry?")
            .setMessage("Cropping or rotating requires clearing the existing markup and redaction areas. You can restore them with Undo.")
            .setNegativeButton("Cancel", null).setPositiveButton("Clear marks") { _, _ ->
                change(edit.copy(marks = emptyList()))
            }.show()
        return false
    }

    private fun enterCrop() {
        if (!allowGeometry()) return
        normal()
        crop = true
        canvas.corners = edit.corners
        hint.text = "Drag the four corners. Include the visible page edges."
        val row = activity.row()
        panel.addView(row)
        row.addView(activity.action("Full image") { canvas.corners = fullScanQuad })
        row.addView(activity.action("Apply crop") {
            val corners = canvas.corners ?: return@action
            if (!ScanImages.validQuad(corners)) {
                activity.tell("Move the corners into a four-sided outline.")
            } else {
                normal()
                change(edit.copy(corners = corners))
            }
        })
        render()
    }

    private fun filters() {
        normal()
        val choices = activity.row()
        activity.scrollRow(panel, choices)
        ScanFilter.entries.forEach { filter ->
            choices.addView(activity.action(filter.label) { change(edit.copy(filter = filter)) })
        }
        hint.text = "Filter · ${edit.filter.label}"
        render()
    }

    private fun bookCurve() {
        if (!allowGeometry()) return
        normal()
        val direction = if (page.bookHalf == 0) 1 else -1
        var draftCurve = edit.bookCurve
        hint.text = "Slide to straighten and widen text near the spine."
        slider(panel, "Spine curvature", 100, abs(draftCurve)) {
            draftCurve = direction * it
            adjustmentPreview = edit.copy(bookCurve = draftCurve).also(::render)
        }
        panel.addView(activity.action("Apply flattening") {
            normal()
            change(edit.copy(bookCurve = draftCurve))
        })
    }

    private fun adjustments() {
        normal()
        val initial = edit
        var brightness = edit.brightness
        var contrast = edit.contrast
        val body = activity.column().apply { setPadding(activity.dp(16), 0, activity.dp(16), 0) }
        fun adjust(label: String, value: Int, update: (Int) -> Unit) =
            slider(body, label, 160, value + 80) {
                update(it - 80)
                adjustmentPreview = edit.copy(brightness = brightness, contrast = contrast).also(::render)
            }
        val first = adjust("Brightness", brightness) { brightness = it }
        val second = adjust("Contrast", contrast) { contrast = it }
        val row = activity.row()
        panel.addView(body)
        panel.addView(row)
        row.addView(activity.action("Reset") { first.progress = 80; second.progress = 80 })
        row.addView(activity.action("Cancel adjustments") { normal(); set(initial) })
        row.addView(activity.action("Apply adjustments") {
            normal()
            change(edit.copy(brightness = brightness, contrast = contrast))
        })
        render()
    }

    private fun markup() {
        normal()
        render()
        val options = listOf(
            "Draw" to MarkKind.Ink, "Rectangle" to MarkKind.Rectangle, "Oval" to MarkKind.Oval,
            "Text box" to MarkKind.Text, "Magic Eraser" to MarkKind.Erase, "Redact area" to MarkKind.Redact
        )
        val modes = activity.row()
        activity.scrollRow(panel, modes)
        modes.addView(activity.action("Pan") {
            canvas.tool = null
            canvas.eyedropper = null
            this@ScanEditor.hint.text = "Pinch to zoom and drag to pan."
        })
        options.forEach { (label, kind) ->
            modes.addView(activity.action(label) {
                canvas.tool = kind
                canvas.eyedropper = null
                this@ScanEditor.hint.text = when (kind) {
                    MarkKind.Text -> "Tap where you want to place the text box."
                    MarkKind.Redact -> "Drag over all content to remove from the exported copy."
                    MarkKind.Erase -> "Brush over small marks to blend them into the local background."
                    else -> "$label · Drag on the page to place markup."
                }
            })
        }
        val optionsRow = activity.row()
        activity.scrollRow(panel, optionsRow)
        optionsRow.addView(activity.action("Color") { pickColor() })
        optionsRow.addView(activity.action("Eyedropper") {
            val previous = canvas.tool
            canvas.tool = null
            this@ScanEditor.hint.text = "Tap a color on the page."
            canvas.eyedropper = {
                markColor = it or 0xff000000.toInt()
                canvas.eyedropper = null
                canvas.tool = previous
                this@ScanEditor.hint.text = "Color selected from the page."
            }
        })
        optionsRow.addView(activity.action("Brush and opacity") {
            val body = activity.column()
            slider(body, "Width", 79, (markWidth * 1000).toInt() - 1) { markWidth = (it + 1) / 1000f }
            slider(body, "Opacity", 250, opacity - 5) { opacity = it + 5 }
            AlertDialog.Builder(activity).setTitle("Brush and opacity").setView(body)
                .setPositiveButton("Done", null).show()
        })
        optionsRow.addView(activity.action("Clear marks") {
            change(edit.copy(marks = emptyList()))
        })
        canvas.onMark = { points ->
            val kind = canvas.tool
            if (kind != null) {
                val gesture = if (kind in listOf(MarkKind.Rectangle, MarkKind.Oval, MarkKind.Redact)) {
                    points.take(2) + points.takeLast(2)
                } else points
                fun add(text: String = "") {
                    change(edit.copy(marks = edit.marks + ScanMark(kind, gesture, markColor, markWidth, opacity, text)))
                }
                when (kind) {
                    MarkKind.Text -> activity.editText("Visible text box", "") { if (it.isNotBlank()) add(it) }
                    MarkKind.Rectangle, MarkKind.Oval, MarkKind.Redact -> {
                        if (kotlin.math.abs(gesture[2] - gesture[0]) > .001 &&
                            kotlin.math.abs(gesture[3] - gesture[1]) > .001) add()
                    }
                    else -> add()
                }
            }
        }
    }

    private fun pickColor() {
        val body = activity.column().apply { setPadding(activity.dp(16), 0, activity.dp(16), 0) }
        val dialog = AlertDialog.Builder(activity).setTitle("Markup color").setView(body)
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Custom hex") { _, _ ->
                activity.editText("Color hex code", "#%06X".format(markColor and 0xffffff)) {
                    try { markColor = Color.parseColor(it.trim()) }
                    catch (_: IllegalArgumentException) { activity.tell("Enter a color like #285746.") }
                }
            }.create()
        val swatches = listOf("Green" to 0xff285746.toInt(), "Black" to Color.BLACK,
            "White" to Color.WHITE, "Blue" to 0xff1859a0.toInt(), "Red" to 0xffa82429.toInt(),
            "Gold" to 0xffffd475.toInt())
        swatches.chunked(3).forEach { group ->
            val row = activity.row()
            body.addView(row)
            group.forEach { (name, color) ->
                row.addView(activity.action(name) { markColor = color; dialog.dismiss() }.apply {
                    backgroundTintList = ColorStateList.valueOf(color)
                    setTextColor(if (name == "White" || name == "Gold") Color.BLACK else Color.WHITE)
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = activity.dp(4) })
            }
        }
        dialog.show()
    }

    private fun slider(body: LinearLayout, label: String, maximum: Int, value: Int, update: (Int) -> Unit): SeekBar {
        body.addView(activity.label(label))
        return SeekBar(activity).apply {
            max = maximum
            progress = value
            contentDescription = label
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) = update(progress)
                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            })
            body.addView(this)
        }
    }

    private fun normal() {
        original = false
        originalButton.text = "Original"
        crop = false
        adjustmentPreview = null
        canvas.corners = null
        canvas.tool = null
        canvas.eyedropper = null
        panel.removeAllViews()
        hint.text = "Pinch to zoom. Use the page tools below."
    }

    private fun change(next: ScanEdit) {
        if (next != edit) {
            undo.addLast(edit)
            if (undo.size > 35) undo.removeFirst()
            redo.clear()
        }
        set(next)
    }

    private fun set(next: ScanEdit) {
        edit = next
        adjustmentPreview = null
        activity.model.pendingEdit = next
        if (crop) canvas.corners = next.corners
        undoButton.isEnabled = undo.isNotEmpty()
        redoButton.isEnabled = redo.isNotEmpty()
        if (hint.text.isEmpty() || hint.text.startsWith("Filter ·")) hint.text = "Filter · ${next.filter.label}"
        render()
    }

    private fun render(preview: ScanEdit = edit) {
        renderer?.cancel()
        val source = store.source(page)
        val raw = original || crop
        renderer = activity.lifecycleScope.launch {
            delay(60)
            try {
                val image = withContext(previewWorker) {
                    val bitmap = if (raw) ScanImages.decode(source, 1400) else ScanImages.render(source, preview, 1400)
                    try { ensureActive(); bitmap } catch (error: kotlinx.coroutines.CancellationException) {
                        bitmap.recycle()
                        throw error
                    }
                }
                canvas.bitmap = image
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (_: Exception) {
                activity.tell("Could not preview the page. Check the crop and try again.")
            }
        }
    }
}
