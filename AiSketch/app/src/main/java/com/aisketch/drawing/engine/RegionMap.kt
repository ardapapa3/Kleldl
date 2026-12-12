package com.aisketch.drawing.engine

import com.aisketch.drawing.ai.AiAnalysis
import com.aisketch.drawing.ai.DetailLevel
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Coarse grid that tells the local engine how much detail each part of the picture deserves.
 * Built from Gemini's regions, or from a centre-weighted prior when AI analysis is unavailable.
 *
 * weight 0..1: low = few/long strokes, light hatching; high = fine strokes, dense hatching.
 */
class RegionMap private constructor(
    private val grid: Int,
    private val weights: FloatArray,
    private val regionIndex: IntArray,
) {
    fun weightAt(nx: Float, ny: Float): Float = weights[cell(nx, ny)]

    /** Index of the smallest AI region containing the point, or -1. */
    fun regionAt(nx: Float, ny: Float): Int = regionIndex[cell(nx, ny)]

    private fun cell(nx: Float, ny: Float): Int {
        val gx = min(grid - 1, max(0, (nx * grid).toInt()))
        val gy = min(grid - 1, max(0, (ny * grid).toInt()))
        return gy * grid + gx
    }

    /** Canny threshold multiplier: >1 keeps fewer edges (low detail), <1 keeps more. */
    fun edgeThresholdScale(weight: Float): Float = Geo.lerp(1.7f, 0.7f, weight)

    /** Minimum-stroke-length multiplier. */
    fun lengthScale(weight: Float): Float = Geo.lerp(1.8f, 0.8f, weight)

    /** Hatch-threshold multiplier: low detail regions get less shading. */
    fun hatchScale(weight: Float): Float = Geo.lerp(0.55f, 1.0f, weight)

    companion object {
        private const val GRID = 64

        /** No AI: slight preference for the centre, where subjects usually are. */
        fun centerPrior(): RegionMap {
            val w = FloatArray(GRID * GRID)
            for (y in 0 until GRID) for (x in 0 until GRID) {
                val dx = (x + 0.5f) / GRID - 0.5f
                val dy = (y + 0.5f) / GRID - 0.5f
                w[y * GRID + x] = 0.5f + 0.25f * exp(-(dx * dx + dy * dy) / 0.12f)
            }
            return RegionMap(GRID, w, IntArray(GRID * GRID) { -1 })
        }

        fun fromAnalysis(a: AiAnalysis): RegionMap {
            val bg = when (a.background) {
                DetailLevel.NONE -> 0.25f
                DetailLevel.LOW -> 0.4f
                DetailLevel.MEDIUM -> 0.6f
                DetailLevel.HIGH -> 0.8f
            }
            val w = FloatArray(GRID * GRID) { bg }
            val idx = IntArray(GRID * GRID) { -1 }
            // Large regions first so smaller (more specific) ones override them.
            val order = a.regions.indices.sortedByDescending { a.regions[it].area }
            for (ri in order) {
                val r = a.regions[ri]
                val detail = when (r.detail) {
                    DetailLevel.NONE -> 0.25f
                    DetailLevel.LOW -> 0.35f
                    DetailLevel.MEDIUM -> 0.65f
                    DetailLevel.HIGH -> 1.0f
                }
                val value = 0.35f * (r.importance / 5f) + 0.65f * detail
                val gx0 = max(0, (r.x0 * GRID).toInt())
                val gx1 = min(GRID - 1, (r.x1 * GRID).toInt())
                val gy0 = max(0, (r.y0 * GRID).toInt())
                val gy1 = min(GRID - 1, (r.y1 * GRID).toInt())
                for (y in gy0..gy1) for (x in gx0..gx1) {
                    w[y * GRID + x] = value
                    idx[y * GRID + x] = ri
                }
            }
            return RegionMap(GRID, blur(w), idx)
        }

        /** One 3x3 box blur pass so detail changes fade in instead of switching on a box edge. */
        private fun blur(src: FloatArray): FloatArray {
            val out = FloatArray(src.size)
            for (y in 0 until GRID) for (x in 0 until GRID) {
                var sum = 0f
                var n = 0
                for (dy in -1..1) for (dx in -1..1) {
                    val xx = x + dx
                    val yy = y + dy
                    if (xx in 0 until GRID && yy in 0 until GRID) {
                        sum += src[yy * GRID + xx]
                        n++
                    }
                }
                out[y * GRID + x] = sum / n
            }
            return out
        }
    }
}
