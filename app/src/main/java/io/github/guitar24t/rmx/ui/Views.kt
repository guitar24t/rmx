package io.github.guitar24t.rmx.ui

import android.content.Context
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.github.guitar24t.rmx.R

/** Small helpers so the few TV screens can be built in code without XML layouts. */
internal fun Context.dp(v: Int): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

internal fun Context.label(text: String, sizeSp: Float = 18f, muted: Boolean = false, bold: Boolean = false) =
    TextView(this).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(ContextCompat.getColor(context, if (muted) R.color.muted else R.color.fg))
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

internal fun Context.tvButton(text: String, onClick: () -> Unit) = Button(this).apply {
    this.text = text
    isAllCaps = false
    textSize = 18f
    setTextColor(ContextCompat.getColor(context, R.color.fg))
    background = ContextCompat.getDrawable(context, R.drawable.focusable_bg)
    setPadding(dp(24), dp(14), dp(24), dp(14))
    isFocusable = true
    setOnClickListener { onClick() }
}

internal fun Context.column(padding: Int = 0) = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(padding, padding, padding, padding)
}

internal fun Context.row() = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
}

internal fun LinearLayout.addWithMargin(v: View, end: Int = 0, bottom: Int = 0) {
    addView(v, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = end; bottomMargin = bottom })
}
