package com.aisketch.drawing.engine

import kotlin.math.max
import kotlin.math.min

/** Receives the pencil movement produced by [DrawingAnimationEngine]. Coordinates are plan pixels. */
interface SegmentSink {
    /** @param kind [StrokeKind.code]; @param pressure 0..1 graphite pressure for this piece. */
    fun segment(kind: Int, x0: Float, y0: Float, x1: Float, y1: Float, pressure: Float)

    /** Current pencil tip position; [down] is false while the pencil travels between strokes. */
    fun penAt(x: Float, y: Float, down: Boolean)
}

/**
 * Time-based playback of a [SketchPlan]. Each call to [advance] draws exactly the pencil
 * distance that fits in the elapsed time, so the animation is smooth at any frame rate and never
 * jumps (large frame gaps are clamped). Every piece of line is emitted once, which keeps
 * semi-transparent strokes from darkening at segment joins.
 *
 * Pure Kotlin: no android.* imports.
 */
class DrawingAnimationEngine(val plan: SketchPlan, speed: DrawingSpeed) {

    private val strokes = plan.strokes
    private val factors = plan.strokeFactors
    private val hopUnits = FloatArray(strokes.size)
    val totalUnits: Float

    private var unitsPerMs = 0.01f
    private var index = 0
    private var posLen = 0f
    private var segIdx = 0
    private var hopLeft = 0f
    private var hopTotal = 0f
    private var prevEndX = 0f
    private var prevEndY = 0f

    var workDone = 0f
        private set
    var finished = strokes.isEmpty()
        private set

    var speed: DrawingSpeed = speed
        set(value) {
            field = value
            recomputeSpeed()
        }

    init {
        var total = 0f
        var px = plan.width / 2f
        var py = plan.height / 2f
        for (i in strokes.indices) {
            val s = strokes[i]
            val d = Geo.dist(px, py, s.startX, s.startY)
            hopUnits[i] = min(HOP_CAP, d / HOP_SPEED_MULT)
            total += hopUnits[i] + s.length / factors[i]
            px = s.endX
            py = s.endY
        }
        totalUnits = max(total, 1e-3f)
        if (strokes.isNotEmpty()) {
            hopLeft = hopUnits[0]
            hopTotal = hopLeft
            prevEndX = plan.width / 2f
            prevEndY = plan.height / 2f
        }
        recomputeSpeed()
    }

    private fun recomputeSpeed() {
        val perSec = (totalUnits / speed.targetSeconds)
            .coerceIn(speed.minDiagPerSec * plan.diagonal, speed.maxDiagPerSec * plan.diagonal)
        unitsPerMs = perSec / 1000f
    }

    /** Estimated total drawing time at the current speed. */
    val estimatedSeconds: Float get() = totalUnits / (unitsPerMs * 1000f)

    /** 0..1 share of the drawing completed (time-weighted). */
    val progress: Float get() = if (finished) 1f else Geo.clamp(workDone / totalUnits, 0f, 1f)

    /**
     * Advances the pencil by [dtMs] milliseconds (clamped to avoid jumps after a stall).
     * @return true if the drawing finished during this call.
     */
    fun advance(dtMs: Float, sink: SegmentSink): Boolean {
        if (finished) return false
        var budget = unitsPerMs * min(max(dtMs, 0f), MAX_STEP_MS)
        var justFinished = false
        while (budget > 0f && !finished) {
            if (hopLeft > 0f) {
                val use = min(budget, hopLeft)
                hopLeft -= use
                budget -= use
                workDone += use
                if (hopLeft > 0f) break
                continue
            }
            val s = strokes[index]
            val f = factors[index]
            val remainingUnits = (s.length - posLen) / f
            if (remainingUnits <= budget) {
                segIdx = emit(s, posLen, s.length, segIdx, sink)
                budget -= remainingUnits
                workDone += remainingUnits
                prevEndX = s.endX
                prevEndY = s.endY
                index++
                posLen = 0f
                segIdx = 0
                if (index >= strokes.size) {
                    finished = true
                    justFinished = true
                    workDone = totalUnits
                } else {
                    hopLeft = hopUnits[index]
                    hopTotal = hopLeft
                }
            } else {
                val adv = budget * f
                segIdx = emit(s, posLen, posLen + adv, segIdx, sink)
                posLen += adv
                workDone += budget
                budget = 0f
            }
        }
        reportPen(sink)
        return justFinished
    }

    /** Re-emits everything drawn so far (used when the canvas is resized or recreated). */
    fun replay(sink: SegmentSink) {
        val last = if (finished) strokes.size else index
        for (i in 0 until last) emit(strokes[i], 0f, strokes[i].length, 0, sink)
        if (!finished && index < strokes.size && posLen > 0f) emit(strokes[index], 0f, posLen, 0, sink)
        reportPen(sink)
    }

    /** Draws the remaining strokes immediately (skip to the end). */
    fun finishNow(sink: SegmentSink) {
        if (finished) return
        while (index < strokes.size) {
            val s = strokes[index]
            segIdx = emit(s, posLen, s.length, segIdx, sink)
            index++
            posLen = 0f
            segIdx = 0
        }
        finished = true
        workDone = totalUnits
        reportPen(sink)
    }

    /** Restart from the beginning (caller clears the canvas). */
    fun reset() {
        index = 0
        posLen = 0f
        segIdx = 0
        workDone = 0f
        finished = strokes.isEmpty()
        if (strokes.isNotEmpty()) {
            hopLeft = hopUnits[0]
            hopTotal = hopLeft
            prevEndX = plan.width / 2f
            prevEndY = plan.height / 2f
        }
    }

    private fun reportPen(sink: SegmentSink) {
        if (strokes.isEmpty()) return
        if (finished) {
            val s = strokes[strokes.size - 1]
            sink.penAt(s.endX, s.endY, false)
            return
        }
        val s = strokes[index]
        if (hopLeft > 0f) {
            val t = if (hopTotal <= 0f) 1f else 1f - hopLeft / hopTotal
            sink.penAt(Geo.lerp(prevEndX, s.startX, t), Geo.lerp(prevEndY, s.startY, t), false)
        } else {
            val (x, y) = pointAt(s, posLen, segIdx)
            sink.penAt(x, y, true)
        }
    }

    private fun pointAt(s: Stroke, len: Float, seg: Int): Pair<Float, Float> {
        if (s.pointCount < 2) return Pair(s.startX, s.startY)
        val i = min(seg, s.pointCount - 2)
        val segLen = s.cum[i + 1] - s.cum[i]
        val t = if (segLen < 1e-6f) 0f else Geo.clamp((len - s.cum[i]) / segLen, 0f, 1f)
        return Pair(
            s.xy[i * 2] + (s.xy[i * 2 + 2] - s.xy[i * 2]) * t,
            s.xy[i * 2 + 1] + (s.xy[i * 2 + 3] - s.xy[i * 2 + 1]) * t,
        )
    }

    /** Emits the part of [s] between arc lengths [from]..[to]; returns the segment index reached. */
    private fun emit(s: Stroke, from: Float, to: Float, startSeg: Int, sink: SegmentSink): Int {
        val n = s.pointCount
        if (n < 2 || to <= from) return startSeg
        var seg = min(startSeg, n - 2)
        while (seg < n - 2 && s.cum[seg + 1] <= from) seg++
        var a = from
        val code = s.kind.code
        while (a < to - 1e-4f) {
            val segEnd = s.cum[seg + 1]
            val b = min(to, segEnd)
            if (b > a) {
                val (x0, y0) = pointAt(s, a, seg)
                val (x1, y1) = pointAt(s, b, seg)
                sink.segment(code, x0, y0, x1, y1, pressureAt(s, (a + b) * 0.5f))
            }
            a = b
            if (b >= segEnd - 1e-6f) {
                if (seg < n - 2) seg++ else break
            }
        }
        return seg
    }

    private fun pressureAt(s: Stroke, l: Float): Float {
        val len = s.length
        val edge = min(l, len - l)
        val ramp = Geo.smoothstep(edge / (0.14f * len + 3f))
        val noise = Geo.smoothNoise(s.seed, l / 18f) * 0.10f
        return Geo.clamp(s.darkness * (0.5f + 0.5f * ramp) * (1f + noise), 0.05f, 1f)
    }

    private companion object {
        /** Frame gaps longer than this are treated as this long, so resuming never jumps. */
        const val MAX_STEP_MS = 50f

        /** Pen-up travel is this many times faster than drawing. */
        const val HOP_SPEED_MULT = 6f

        /** A single pen-up hop never costs more than this many work units. */
        const val HOP_CAP = 70f
    }
}
