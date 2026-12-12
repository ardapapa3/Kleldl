package com.aisketch.drawing.engine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure geometry helpers shared by the drawing pipeline. Nothing in this file touches android.*,
 * so everything here is unit-testable on a plain JVM.
 *
 * Polylines are stored as interleaved x,y floats: [x0, y0, x1, y1, ...].
 */

/** Deterministic PRNG (SplitMix64) so a given image always produces the same drawing. */
class Rng(seed: Long) {
    private var state: Long = seed xor GAMMA

    fun nextLong(): Long {
        state += GAMMA
        var z = state
        z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
        z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
        return z xor (z ushr 31)
    }

    /** Uniform in [0, 1). */
    fun nextFloat(): Float = (nextLong() ushr 40).toInt() / 16777216f

    fun range(a: Float, b: Float): Float = a + (b - a) * nextFloat()

    fun nextInt(bound: Int): Int = ((nextLong() ushr 33) % bound).toInt()

    /** Standard normal (Box-Muller). */
    fun gaussian(): Float {
        val u1 = max(nextFloat(), 1e-7f)
        val u2 = nextFloat()
        return (sqrt(-2.0 * ln(u1.toDouble())) * cos(2.0 * PI * u2)).toFloat()
    }

    private companion object {
        const val GAMMA = -0x61c8864680b583ebL
    }
}

object Geo {

    fun clamp(v: Float, lo: Float, hi: Float): Float = if (v < lo) lo else if (v > hi) hi else v

    fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    fun smoothstep(t: Float): Float {
        val c = clamp(t, 0f, 1f)
        return c * c * (3f - 2f * c)
    }

    fun dist(ax: Float, ay: Float, bx: Float, by: Float): Float = hypot(bx - ax, by - ay)

    /** Integer hash -> [0, 1). */
    fun hash01(seed: Int, i: Int): Float {
        var h = seed * -0x61c88647 + i * 0x2c1b3c6d
        h = h xor (h ushr 15)
        h *= -0x7a143595
        h = h xor (h ushr 13)
        h *= -0x3d4d51cb
        h = h xor (h ushr 16)
        return (h ushr 8) / 16777216f
    }

    /** Smooth 1-D value noise in [-1, 1]. */
    fun smoothNoise(seed: Int, t: Float): Float {
        val i = floor(t).toInt()
        val f = t - i
        val a = hash01(seed, i) * 2f - 1f
        val b = hash01(seed, i + 1) * 2f - 1f
        val s = f * f * (3f - 2f * f)
        return a + (b - a) * s
    }

    fun polyLength(p: FloatArray): Float {
        var len = 0f
        var i = 2
        while (i < p.size) {
            len += hypot(p[i] - p[i - 2], p[i + 1] - p[i - 1])
            i += 2
        }
        return len
    }

    fun isClosed(p: FloatArray, tol: Float = 2.5f): Boolean {
        if (p.size < 8) return false
        return dist(p[0], p[1], p[p.size - 2], p[p.size - 1]) <= tol
    }

    private fun pointSegDist(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
        val dx = bx - ax
        val dy = by - ay
        val l2 = dx * dx + dy * dy
        if (l2 < 1e-9f) return hypot(px - ax, py - ay)
        var t = ((px - ax) * dx + (py - ay) * dy) / l2
        t = clamp(t, 0f, 1f)
        return hypot(px - (ax + t * dx), py - (ay + t * dy))
    }

    /** Douglas-Peucker simplification (iterative, no recursion). */
    fun simplify(p: FloatArray, eps: Float): FloatArray {
        val n = p.size / 2
        if (n <= 2 || eps <= 0f) return p
        val keep = BooleanArray(n)
        keep[0] = true
        keep[n - 1] = true
        val stack = ArrayDeque<Int>()
        stack.addLast(0)
        stack.addLast(n - 1)
        while (stack.isNotEmpty()) {
            val b = stack.removeLast()
            val a = stack.removeLast()
            if (b <= a + 1) continue
            var maxD = -1f
            var idx = -1
            val ax = p[a * 2]
            val ay = p[a * 2 + 1]
            val bx = p[b * 2]
            val by = p[b * 2 + 1]
            for (i in a + 1 until b) {
                val d = pointSegDist(p[i * 2], p[i * 2 + 1], ax, ay, bx, by)
                if (d > maxD) {
                    maxD = d
                    idx = i
                }
            }
            if (maxD > eps && idx > 0) {
                keep[idx] = true
                stack.addLast(a)
                stack.addLast(idx)
                stack.addLast(idx)
                stack.addLast(b)
            }
        }
        var count = 0
        for (k in keep) if (k) count++
        val out = FloatArray(count * 2)
        var o = 0
        for (i in 0 until n) {
            if (keep[i]) {
                out[o++] = p[i * 2]
                out[o++] = p[i * 2 + 1]
            }
        }
        return out
    }

    /** Moving-average smoothing that keeps open-polyline endpoints fixed. */
    fun smoothAverage(p: FloatArray, radius: Int, closed: Boolean): FloatArray {
        val n = p.size / 2
        if (n < 3 || radius <= 0) return p
        val out = FloatArray(p.size)
        for (i in 0 until n) {
            var sx = 0f
            var sy = 0f
            var cnt = 0
            if (closed) {
                for (k in -radius..radius) {
                    val j = ((i + k) % n + n) % n
                    sx += p[j * 2]
                    sy += p[j * 2 + 1]
                    cnt++
                }
            } else {
                val r = min(radius, min(i, n - 1 - i))
                for (k in -r..r) {
                    sx += p[(i + k) * 2]
                    sy += p[(i + k) * 2 + 1]
                    cnt++
                }
            }
            out[i * 2] = sx / cnt
            out[i * 2 + 1] = sy / cnt
        }
        return out
    }

    /** Chaikin corner cutting. Open polylines keep their end points. */
    fun chaikin(p: FloatArray, iterations: Int, closed: Boolean): FloatArray {
        var cur = p
        repeat(iterations) {
            val n = cur.size / 2
            if (n < 3) return cur
            val segs = if (closed) n else n - 1
            val out = FloatArray(if (closed) n * 4 else (segs * 2 + 2) * 2)
            var o = 0
            if (!closed) {
                out[o++] = cur[0]
                out[o++] = cur[1]
            }
            for (i in 0 until segs) {
                val j = (i + 1) % n
                val ax = cur[i * 2]
                val ay = cur[i * 2 + 1]
                val bx = cur[j * 2]
                val by = cur[j * 2 + 1]
                out[o++] = 0.75f * ax + 0.25f * bx
                out[o++] = 0.75f * ay + 0.25f * by
                out[o++] = 0.25f * ax + 0.75f * bx
                out[o++] = 0.25f * ay + 0.75f * by
            }
            if (!closed) {
                out[o++] = cur[cur.size - 2]
                out[o++] = cur[cur.size - 1]
            }
            cur = if (o == out.size) out else out.copyOf(o)
        }
        return cur
    }

    /** Resample to (approximately) uniform spacing; first and last points are kept. */
    fun resample(p: FloatArray, step: Float): FloatArray {
        val n = p.size / 2
        if (n < 2) return p
        val total = polyLength(p)
        if (total < 1e-3f) return floatArrayOf(p[0], p[1], p[0], p[1])
        val count = max(1, (total / step).toInt())
        val actual = total / count
        val out = FloatArray((count + 1) * 2)
        out[0] = p[0]
        out[1] = p[1]
        var seg = 0
        var segStart = 0f
        var segLen = hypot(p[2] - p[0], p[3] - p[1])
        for (k in 1..count) {
            val target = k * actual
            while (seg < n - 2 && segStart + segLen < target) {
                segStart += segLen
                seg++
                segLen = hypot(p[(seg + 1) * 2] - p[seg * 2], p[(seg + 1) * 2 + 1] - p[seg * 2 + 1])
            }
            val t = if (segLen < 1e-6f) 0f else clamp((target - segStart) / segLen, 0f, 1f)
            out[k * 2] = p[seg * 2] + (p[(seg + 1) * 2] - p[seg * 2]) * t
            out[k * 2 + 1] = p[seg * 2 + 1] + (p[(seg + 1) * 2 + 1] - p[seg * 2 + 1]) * t
        }
        out[out.size - 2] = p[p.size - 2]
        out[out.size - 1] = p[p.size - 1]
        return out
    }

    /** Low-frequency perpendicular wobble so strokes look hand drawn instead of machine traced. */
    fun wobble(p: FloatArray, amplitude: Float, wavelength: Float, seed: Int): FloatArray {
        val n = p.size / 2
        if (n < 3 || amplitude <= 0f) return p
        val out = p.copyOf()
        var acc = 0f
        for (i in 0 until n) {
            if (i > 0) acc += hypot(p[i * 2] - p[(i - 1) * 2], p[i * 2 + 1] - p[(i - 1) * 2 + 1])
            val a = max(0, i - 1)
            val b = min(n - 1, i + 1)
            var tx = p[b * 2] - p[a * 2]
            var ty = p[b * 2 + 1] - p[a * 2 + 1]
            val tl = hypot(tx, ty)
            if (tl < 1e-6f) continue
            tx /= tl
            ty /= tl
            // fade the wobble in/out so strokes still start and end where planned
            val edge = min(i, n - 1 - i).toFloat()
            val fade = clamp(edge / 3f, 0f, 1f)
            val off = smoothNoise(seed, acc / wavelength) * amplitude * fade
            out[i * 2] = p[i * 2] - ty * off
            out[i * 2 + 1] = p[i * 2 + 1] + tx * off
        }
        return out
    }

    fun reversed(p: FloatArray): FloatArray {
        val n = p.size / 2
        val out = FloatArray(p.size)
        for (i in 0 until n) {
            out[i * 2] = p[(n - 1 - i) * 2]
            out[i * 2 + 1] = p[(n - 1 - i) * 2 + 1]
        }
        return out
    }

    fun degToRad(d: Float): Float = (d * PI / 180.0).toFloat()

    fun unitX(angleDeg: Float): Float = cos(degToRad(angleDeg))
    fun unitY(angleDeg: Float): Float = sin(degToRad(angleDeg))

    fun absf(v: Float): Float = abs(v)
}
