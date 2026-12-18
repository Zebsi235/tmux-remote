package com.zebsi.tmuxremote

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.widget.TextView

/** The app's colours and the few shapes its screens are built from. */
object Look {
    val background = Color.rgb(0x10, 0x14, 0x18)
    val card = Color.rgb(0x18, 0x1F, 0x26)
    val line = Color.rgb(0x2A, 0x35, 0x40)
    val green = Color.rgb(0x5F, 0xD7, 0x87)
    val red = Color.rgb(0xE5, 0x48, 0x4D)
    val text = Color.rgb(0xE8, 0xED, 0xF2)
    val dim = Color.rgb(0x8A, 0x97, 0xA5)
    val onGreen = Color.rgb(0x0B, 0x1A, 0x12)

    fun dp(ctx: Context, v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).toInt()

    /** A filled shape with round corners, with an outline when [stroke] is given, that shows a ripple when pressed. */
    fun shape(ctx: Context, fill: Int, radiusDp: Int, stroke: Int? = null): RippleDrawable {
        val body = GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(ctx, radiusDp).toFloat()
            if (stroke != null) setStroke(dp(ctx, 1), stroke)
        }
        return RippleDrawable(ColorStateList.valueOf(Color.argb(0x40, 0xFF, 0xFF, 0xFF)), body, body)
    }

    /** A button: filled with [fill], or only outlined when [fill] is null. */
    fun button(ctx: Context, label: String, fill: Int?, textColor: Int, onClick: () -> Unit) = TextView(ctx).apply {
        text = label
        gravity = Gravity.CENTER
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(dp(ctx, 16), dp(ctx, 14), dp(ctx, 16), dp(ctx, 14))
        background = if (fill != null) shape(ctx, fill, 14) else shape(ctx, Color.TRANSPARENT, 14, line)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }
}
