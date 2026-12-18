package com.personal.pdfreader

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView

internal val scanSurface = Color.rgb(18, 37, 31)
internal val scanPanel = Color.rgb(29, 52, 43)
internal val scanInk = Color.rgb(240, 248, 239)
internal val scanMuted = Color.rgb(182, 207, 193)
internal val scanAccent = Color.rgb(206, 235, 186)

internal fun ScanActivity.rounded(fill: Int, radius: Int, border: Int = Color.TRANSPARENT) =
    GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (border != Color.TRANSPARENT) setStroke(dp(1), border)
    }

internal fun ScanActivity.scanTouch(fill: Int, radius: Int, border: Int = Color.TRANSPARENT) =
    RippleDrawable(ColorStateList.valueOf(0x33e1f2dd),
        rounded(fill, radius, border), rounded(Color.WHITE, radius))

internal fun ScanActivity.scanText(value: String, size: Float, color: Int = scanInk) =
    TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        gravity = Gravity.CENTER
    }

internal fun ScanActivity.scanAction(value: String, prominent: Boolean = false, click: () -> Unit) =
    action(value) { click() }.apply {
        minHeight = dp(48)
        backgroundTintList = ColorStateList.valueOf(if (prominent) scanAccent else scanPanel)
        setTextColor(if (prominent) scanSurface else scanInk)
        setPadding(dp(12), 0, dp(12), 0)
        maxLines = 1
    }

internal fun ScanActivity.scanIcon(icon: Int, description: String, click: () -> Unit) =
    ImageButton(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        contentDescription = description
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(scanInk)
        background = scanTouch(scanPanel, 16)
        setOnClickListener { click() }
    }

internal fun ScanActivity.addScanCell(row: LinearLayout, view: View) {
    row.addView(FrameLayout(this).apply {
        addView(view, FrameLayout.LayoutParams(
            view.layoutParams?.width ?: dp(48), view.layoutParams?.height ?: dp(48), Gravity.CENTER
        ))
    }, LinearLayout.LayoutParams(0, dp(68), 1f))
}
