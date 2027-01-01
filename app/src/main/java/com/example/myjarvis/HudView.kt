package com.example.myjarvis

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.view.View

class HudView(context: Context) : View(context) {
    var color = 0
    var speed = 1f
    var label = "자비스"
    private var angle = 0f
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 10f
        pathEffect = DashPathEffect(floatArrayOf(38f, 20f), 0f)
    }
    private val core = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        setShadowLayer(8f, 0f, 0f, Color.BLACK)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(cx, cy) * 0.85f
        ring.color = color
        canvas.save()
        canvas.rotate(angle, cx, cy)
        canvas.drawCircle(cx, cy, r, ring)
        canvas.rotate(-angle * 2.5f, cx, cy)
        canvas.drawCircle(cx, cy, r * 0.7f, ring)
        canvas.restore()
        core.color = color
        core.alpha = 80
        canvas.drawCircle(cx, cy, r * 0.48f, core)
        core.alpha = 240
        canvas.drawCircle(cx, cy, r * 0.25f, core)

        if (label.isNotBlank()) {
            val shown = if (label.length > 6) label.take(6) else label
            textPaint.textSize = (r * 0.22f).coerceAtMost(r * 0.72f / shown.length.coerceAtLeast(1) * 1.45f)
            val fm = textPaint.fontMetrics
            val ty = cy - (fm.ascent + fm.descent) / 2f
            canvas.drawText(shown, cx, ty, textPaint)
        }

        angle = (angle + speed) % 720f
        postInvalidateDelayed(30L)
    }
}
