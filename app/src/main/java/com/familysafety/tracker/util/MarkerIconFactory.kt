package com.familysafety.tracker.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable

object MarkerIconFactory {

    fun createCurrentUserIcon(context: Context): Drawable {
        val density = context.resources.displayMetrics.density
        val sizePx = (40f * density).toInt()
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val center = sizePx / 2f

        // Soft outer halo
        val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(65, 25, 118, 210)
            style = Paint.Style.FILL
        }
        canvas.drawCircle(center, center, 18f * density, haloPaint)

        // White border
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
            setShadowLayer(3f * density, 0f, 1.5f * density, Color.argb(90, 0, 0, 0))
        }
        canvas.drawCircle(center, center, 11f * density, borderPaint)

        // Bright blue inner dot
        val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#1976D2")
            style = Paint.Style.FILL
        }
        canvas.drawCircle(center, center, 8f * density, corePaint)

        return BitmapDrawable(context.resources, bitmap)
    }

    fun createMemberPinIcon(
        context: Context,
        name: String,
        isOnline: Boolean,
        isSos: Boolean = false
    ): Drawable {
        val density = context.resources.displayMetrics.density
        val widthPx = (44f * density).toInt()
        val heightPx = (52f * density).toInt()
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val mainColor = when {
            isSos -> Color.parseColor("#D32F2F")
            isOnline -> Color.parseColor("#00897B")
            else -> Color.parseColor("#607D8B")
        }

        val cx = widthPx / 2f
        val cy = 20f * density
        val radius = 17f * density

        // Pin pointer triangle at bottom
        val pinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = mainColor
            style = Paint.Style.FILL
        }
        val pointerPath = Path().apply {
            moveTo(cx - 8f * density, cy + radius - 4f * density)
            lineTo(cx + 8f * density, cy + radius - 4f * density)
            lineTo(cx, heightPx - 2f * density)
            close()
        }
        canvas.drawPath(pointerPath, pinPaint)

        // White outer circle
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        canvas.drawCircle(cx, cy, radius + 2.5f * density, borderPaint)

        // Colored main circle
        canvas.drawCircle(cx, cy, radius, pinPaint)

        // Member initials
        val initials = extractInitials(name)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = if (initials.length > 1) 13f * density else 15f * density
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val textBounds = Rect()
        textPaint.getTextBounds(initials, 0, initials.length, textBounds)
        canvas.drawText(initials, cx, cy + textBounds.height() / 2f, textPaint)

        // Small status dot at top-right of the pin
        val statusBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val statusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isOnline) Color.parseColor("#4CAF50") else Color.parseColor("#9E9E9E")
            style = Paint.Style.FILL
        }
        val dotX = cx + radius * 0.72f
        val dotY = cy - radius * 0.72f
        canvas.drawCircle(dotX, dotY, 6f * density, statusBorder)
        canvas.drawCircle(dotX, dotY, 4.5f * density, statusPaint)

        return BitmapDrawable(context.resources, bitmap)
    }

    private fun extractInitials(name: String): String {
        val parts = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return when {
            parts.isEmpty() -> "?"
            parts.size == 1 -> parts[0].take(2).uppercase()
            else -> "${parts[0].first()}${parts[1].first()}".uppercase()
        }
    }
}
