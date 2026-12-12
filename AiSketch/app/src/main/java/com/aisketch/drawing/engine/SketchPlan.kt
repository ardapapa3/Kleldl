package com.aisketch.drawing.engine

import kotlin.math.hypot

enum class Layer { TEMP, FINAL }

/**
 * Logical drawing phases, in the order an artist would work.
 * GUIDE and CONSTRUCTION live on the temporary layer that Automatic Sketch Cleanup removes.
 */
enum class StrokeKind(val code: Int, val layer: Layer) {
    GUIDE(0, Layer.TEMP),
    CONSTRUCTION(1, Layer.TEMP),
    OUTLINE(2, Layer.FINAL),
    DETAIL(3, Layer.FINAL),
    SHADE(4, Layer.FINAL);

    companion object {
        fun fromCode(code: Int): StrokeKind = values().firstOrNull { it.code == code } ?: OUTLINE
    }
}

/**
 * One continuous pencil stroke. Coordinates are in working-image pixels
 * (x: 0..width, y: 0..height); the canvas view maps them onto the page.
 */
class Stroke(
    val kind: StrokeKind,
    val xy: FloatArray,
    /** Base graphite darkness 0..1. */
    val darkness: Float,
    /** Relative line width (1 = nominal). */
    val widthScale: Float,
    val seed: Int,
) {
    val layer: Layer get() = kind.layer
    val pointCount: Int = xy.size / 2

    /** Cumulative arc length at every vertex. */
    val cum: FloatArray = FloatArray(pointCount).also { c ->
        for (i in 1 until pointCount) {
            c[i] = c[i - 1] + hypot(xy[i * 2] - xy[(i - 1) * 2], xy[i * 2 + 1] - xy[(i - 1) * 2 + 1])
        }
    }
    val length: Float = if (pointCount > 0) cum[pointCount - 1] else 0f

    val startX: Float get() = xy[0]
    val startY: Float get() = xy[1]
    val endX: Float get() = xy[xy.size - 2]
    val endY: Float get() = xy[xy.size - 1]
}

/** A named batch of strokes that is drawn together (spec stage 4: "logical groups"). */
class StrokeGroup(
    val name: String,
    val kind: StrokeKind,
    val strokes: List<Stroke>,
    /** Pencil speed multiplier for this phase (hatching is quicker than outlining). */
    val speedFactor: Float,
)

class SketchPlan(
    val width: Int,
    val height: Int,
    val groups: List<StrokeGroup>,
    /** True when Gemini's analysis influenced the plan; false for the local fallback. */
    val aiGuided: Boolean,
) {
    val strokes: List<Stroke> = groups.flatMap { it.strokes }
    val strokeFactors: FloatArray = FloatArray(strokes.size).also { f ->
        var i = 0
        for (g in groups) for (s in g.strokes) f[i++] = g.speedFactor
    }
    val tempStrokes: List<Stroke> = strokes.filter { it.layer == Layer.TEMP }
    val diagonal: Float = hypot(width.toFloat(), height.toFloat())
    val totalLength: Float = strokes.sumOf { it.length.toDouble() }.toFloat()
}
