package com.example.pooloverlay

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.hypot

data class TrackResult(
    val cueBall: PointF?,
    val targetBall: PointF?,
    val predictedPath: List<PointF>,
    val flightTrail: List<PointF>
)

class PoolTracker {

    private var prevFrame: Bitmap? = null
    private var lastCuePos: PointF? = null
    private var lastTargetPos: PointF? = null
    private val flightTrail = ArrayDeque<PointF>()
    private val maxTrailPoints = 24

    fun resetFlight() {
        flightTrail.clear()
        lastTargetPos = null
    }

    fun analyzeFrame(
        bitmap: Bitmap,
        tableRect: RectF,
        ballRadius: Float,
        manualAimDir: PointF? = null
    ): TrackResult {
        val cue = detectCueBall(bitmap, tableRect, ballRadius) ?: lastCuePos
        val movingBall = detectMovingBall(bitmap, tableRect, ballRadius, cue)

        val predicted = if (cue != null) {
            val aimTarget = movingBall ?: findCandidateBallAlongRay(bitmap, tableRect, cue, manualAimDir, ballRadius)
            if (aimTarget != null) {
                computeImpactAndBounces(cue, aimTarget, tableRect, ballRadius)
            } else {
                emptyList()
            }
        } else {
            emptyList()
        }

        if (cue != null) {
            lastCuePos = PointF(cue.x, cue.y)
        }

        val current = prevFrame
        prevFrame = bitmap.copy(Bitmap.Config.ARGB_8888, false)
        current?.recycle()

        return TrackResult(
            cueBall = cue,
            targetBall = movingBall,
            predictedPath = predicted,
            flightTrail = flightTrail.toList()
        )
    }

    private fun detectCueBall(bitmap: Bitmap, tableRect: RectF, ballRadius: Float): PointF? {
        val left = tableRect.left.toInt().coerceIn(0, bitmap.width - 1)
        val right = tableRect.right.toInt().coerceIn(left + 1, bitmap.width)
        val top = tableRect.top.toInt().coerceIn(0, bitmap.height - 1)
        val bottom = tableRect.bottom.toInt().coerceIn(top + 1, bitmap.height)

        val step = 6
        val whitePoints = ArrayList<PointF>()

        for (y in top until bottom step step) {
            for (x in left until right step step) {
                val p = bitmap.getPixel(x, y)
                val minC = minOf(Color.red(p), Color.green(p), Color.blue(p))
                val maxC = maxOf(Color.red(p), Color.green(p), Color.blue(p))
                if (minC >= 210 && (maxC - minC) <= 28) {
                    whitePoints.add(PointF(x.toFloat(), y.toFloat()))
                }
            }
        }

        if (whitePoints.size < 4) return null

        val radius = (ballRadius * 1.4f).coerceAtLeast(28f)
        val r2 = radius * radius
        var bestCenter: PointF? = null
        var bestCount = 0

        for (seed in whitePoints) {
            var sx = 0f
            var sy = 0f
            var cnt = 0
            for (pt in whitePoints) {
                val dx = pt.x - seed.x
                val dy = pt.y - seed.y
                if (dx * dx + dy * dy <= r2) {
                    sx += pt.x
                    sy += pt.y
                    cnt++
                }
            }
            if (cnt > bestCount) {
                bestCount = cnt
                bestCenter = PointF(sx / cnt, sy / cnt)
            }
        }

        return if (bestCount >= 4) bestCenter else null
    }

    private fun detectMovingBall(
        bitmap: Bitmap,
        tableRect: RectF,
        ballRadius: Float,
        cuePos: PointF?
    ): PointF? {
        val prev = prevFrame ?: return null
        if (prev.width != bitmap.width || prev.height != bitmap.height) return null

        val left = tableRect.left.toInt().coerceIn(0, bitmap.width - 1)
        val right = tableRect.right.toInt().coerceIn(left + 1, bitmap.width)
        val top = tableRect.top.toInt().coerceIn(0, bitmap.height - 1)
        val bottom = tableRect.bottom.toInt().coerceIn(top + 1, bitmap.height)

        val step = 8
        val diffThreshold = 42
        var sumX = 0f
        var sumY = 0f
        var count = 0

        val minCueDistSq = (ballRadius * 2.2f).let { it * it }

        for (y in top until bottom step step) {
            for (x in left until right step step) {
                if (cuePos != null) {
                    val dxCue = x - cuePos.x
                    val dyCue = y - cuePos.y
                    if (dxCue * dxCue + dyCue * dyCue < minCueDistSq) continue
                }

                val c1 = prev.getPixel(x, y)
                val c2 = bitmap.getPixel(x, y)
                val diff = abs(Color.red(c1) - Color.red(c2)) +
                    abs(Color.green(c1) - Color.green(c2)) +
                    abs(Color.blue(c1) - Color.blue(c2))

                if (diff > diffThreshold * 3) {
                    sumX += x.toFloat()
                    sumY += y.toFloat()
                    count++
                }
            }
        }

        if (count < 5) {
            return lastTargetPos
        }

        val center = PointF(sumX / count, sumY / count)
        lastTargetPos = center

        flightTrail.addLast(PointF(center.x, center.y))
        while (flightTrail.size > maxTrailPoints) {
            flightTrail.removeFirst()
        }
        return center
    }

    private fun findCandidateBallAlongRay(
        bitmap: Bitmap,
        tableRect: RectF,
        cue: PointF,
        aimDir: PointF?,
        ballRadius: Float
    ): PointF? {
        val dir = aimDir ?: PointF(1f, 0f)
        val len = hypot(dir.x, dir.y)
        if (len < 1e-4f) return null
        val nx = dir.x / len
        val ny = dir.y / len

        var dist = ballRadius * 2.5f
        val maxDist = hypot(tableRect.width(), tableRect.height())
        while (dist < maxDist) {
            val px = cue.x + nx * dist
            val py = cue.y + ny * dist
            if (!tableRect.contains(px, py)) break
            val xi = px.toInt()
            val yi = py.toInt()
            val p = bitmap.getPixel(xi, yi)
            val lum = (Color.red(p) + Color.green(p) + Color.blue(p)) / 3
            if (lum < 175 && Color.alpha(p) > 200) {
                return PointF(px, py)
            }
            dist += ballRadius * 0.4f
        }
        return null
    }

    private fun computeImpactAndBounces(
        cue: PointF,
        target: PointF,
        tableRect: RectF,
        ballRadius: Float
    ): List<PointF> {
        var dx = target.x - cue.x
        var dy = target.y - cue.y
        val len = hypot(dx, dy)
        if (len < 1e-4f) return emptyList()
        dx /= len
        dy /= len

        val points = ArrayList<PointF>()
        var cx = target.x
        var cy = target.y
        points.add(PointF(cx, cy))

        val r = ballRadius * 0.6f
        for (bounce in 0 until 2) {
            var tMin = Float.POSITIVE_INFINITY
            var hitNormalX = 0f
            var hitNormalY = 0f

            if (dx < 0) {
                val t = (tableRect.left + r - cx) / dx
                if (t > 0 && t < tMin) { tMin = t; hitNormalX = 1f; hitNormalY = 0f }
            } else if (dx > 0) {
                val t = (tableRect.right - r - cx) / dx
                if (t > 0 && t < tMin) { tMin = t; hitNormalX = -1f; hitNormalY = 0f }
            }

            if (dy < 0) {
                val t = (tableRect.top + r - cy) / dy
                if (t > 0 && t < tMin) { tMin = t; hitNormalX = 0f; hitNormalY = 1f }
            } else if (dy > 0) {
                val t = (tableRect.bottom - r - cy) / dy
                if (t > 0 && t < tMin) { tMin = t; hitNormalX = 0f; hitNormalY = -1f }
            }

            if (!tMin.isFinite()) break
            cx += dx * tMin
            cy += dy * tMin
            points.add(PointF(cx, cy))

            val dot = dx * hitNormalX + dy * hitNormalY
            dx -= 2f * dot * hitNormalX
            dy -= 2f * dot * hitNormalY
        }
        return points
    }
}
