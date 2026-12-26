package com.example.pooloverlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

class PoolLinesView(context: Context) : View(context) {

    var editMode: Boolean = false
    val tableRect = RectF()
    var ballRadius: Float = 26f

    var cuePos: PointF? = null
    var aimDir: PointF = PointF(1f, 0f)
    var predictedPath: List<PointF> = emptyList()
    var flightTrail: List<PointF> = emptyList()

    private val cuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 0, 255, 180)
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }

    private val predictPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 255, 220, 60)
        style = Paint.Style.STROKE
        strokeWidth = 4f
        pathEffect = DashPathEffect(floatArrayOf(18f, 12f), 0f)
    }

    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(240, 255, 90, 90)
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }

    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        tableRect.set(w * 0.14f, h * 0.16f, w * 0.86f, h * 0.88f)
        ballRadius = (h * 0.036f).coerceAtLeast(18f)
        if (cuePos == null) {
            cuePos = PointF(w * 0.35f, h * 0.55f)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cue = cuePos ?: return

        canvas.drawCircle(cue.x, cue.y, ballRadius, markerPaint)

        val endX = cue.x + aimDir.x * width
        val endY = cue.y + aimDir.y * height
        canvas.drawLine(cue.x, cue.y, endX, endY, cuePaint)

        if (predictedPath.size >= 2) {
            for (i in 0 until predictedPath.size - 1) {
                val a = predictedPath[i]
                val b = predictedPath[i + 1]
                canvas.drawLine(a.x, a.y, b.x, b.y, predictPaint)
            }
        }

        if (flightTrail.size >= 2) {
            for (i in 0 until flightTrail.size - 1) {
                val a = flightTrail[i]
                val b = flightTrail[i + 1]
                canvas.drawLine(a.x, a.y, b.x, b.y, trailPaint)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!editMode) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                val cue = cuePos ?: PointF(event.x, event.y).also { cuePos = it }
                val dx = event.x - cue.x
                val dy = event.y - cue.y
                val len = hypot(dx, dy)
                if (len > 12f) {
                    aimDir.set(dx / len, dy / len)
                } else {
                    cue.set(event.x, event.y)
                }
                invalidate()
                return true
            }
        }
        return false
    }
}
