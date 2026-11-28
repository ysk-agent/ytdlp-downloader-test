package dev.moriya.ytdltest

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.widget.TextView

object Ui {
    const val BG = 0xFF0B0B10.toInt()
    const val SURFACE = 0xFF17171F.toInt()
    const val TEXT = 0xFFF5F5F7.toInt()
    const val MUTED = 0xFFB9B9C4.toInt()
    const val ACCENT = 0xFFFFB37A.toInt()
    const val OK = 0xFF7AE08A.toInt()
    const val NG = 0xFFFF7A7A.toInt()

    fun text(ctx: Context, s: String, sizeSp: Float, color: Int = TEXT, bold: Boolean = false): TextView =
        TextView(ctx).apply {
            text = s
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    fun rounded(color: Int, radiusDp: Int, ctx: Context): GradientDrawable =
        GradientDrawable().apply { setColor(color); cornerRadius = ctx.dp(radiusDp).toFloat() }

    fun chip(ctx: Context, s: String, active: Boolean = false): TextView =
        text(ctx, s, 13f, if (active) 0xFF000000.toInt() else TEXT, true).apply {
            background = rounded(if (active) ACCENT else SURFACE, 16, ctx)
            setPadding(ctx.dp(14), ctx.dp(7), ctx.dp(14), ctx.dp(7))
            isClickable = true
        }

    fun fmtBytes(n: Long): String = when {
        n <= 0 -> "0 B"
        n < 1000 -> "$n B"
        n < 1000_000 -> "%.1f KB".format(n / 1000.0)
        n < 1000_000_000 -> "%.1f MB".format(n / 1_000_000.0)
        else -> "%.2f GB".format(n / 1_000_000_000.0)
    }

    fun fmtSpeed(bps: Double): String =
        if (bps <= 0) "—" else "${fmtBytes(bps.toLong())}/s"
}
