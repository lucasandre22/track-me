package com.lucas.trackme

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable

/** Same palette and "ink outline + hard shadow" look as the web page. */
object Ui {
    val INK = Color.parseColor("#1D1B18")
    val PAPER = Color.parseColor("#F6F0E4")
    val ACCENT = Color.parseColor("#E4572E")

    fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).toInt()

    fun rect(c: Context, fill: Int, radius: Int, stroke: Int = 2) = GradientDrawable().apply {
        setColor(fill); cornerRadius = dp(c, radius).toFloat(); if (stroke > 0) setStroke(dp(c, stroke), INK)
    }

    fun shadowed(c: Context, fill: Int, radius: Int, off: Int): LayerDrawable {
        val o = dp(c, off)
        return LayerDrawable(arrayOf(rect(c, INK, radius, 0), rect(c, fill, radius))).apply {
            setLayerInset(0, o, o, 0, 0); setLayerInset(1, 0, 0, o, o)
        }
    }
}
