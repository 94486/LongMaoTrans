package com.longmaotrans.app.overlay

import android.content.Context
import android.graphics.Point
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.view.Display

object UiUtils {
    fun dp(context: Context, value: Float): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun density(context: Context): Float = context.resources.displayMetrics.density

    @Suppress("DEPRECATION")
    fun screenSize(context: Context): Point {
        return try {
            val dm = context.getSystemService(DisplayManager::class.java)
            val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
            val p = Point()
            display.getRealSize(p)
            if (p.x > 0 && p.y > 0) p else Point(
                context.resources.displayMetrics.widthPixels,
                context.resources.displayMetrics.heightPixels
            )
        } catch (_: Throwable) {
            Point(context.resources.displayMetrics.widthPixels, context.resources.displayMetrics.heightPixels)
        }
    }

    fun rounded(color: Int, radiusPx: Float): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = radiusPx
    }

    fun roundedStroke(color: Int, radiusPx: Float, strokeWidth: Int, strokeColor: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = radiusPx
            setStroke(strokeWidth, strokeColor)
        }
}
