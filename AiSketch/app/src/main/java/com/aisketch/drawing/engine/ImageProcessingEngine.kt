package com.aisketch.drawing.engine

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** A traced edge: pixel-centre coordinates in working-image space. */
class EdgeChain(val xy: FloatArray, val closed: Boolean, val strength: Float)

class ProcessedImage(
    val width: Int,
    val height: Int,
    /** Contrast-stretched, lightly blurred luminance used for shading. */
    val tone: FloatArray,
    val chains: List<EdgeChain>,
)

/**
 * Local computer-vision stage: contrast normalisation, Gaussian blur, Sobel gradients,
 * non-maximum suppression, hysteresis thresholding (with per-region sensitivity from
 * [RegionMap]), Zhang-Suen thinning and contour tracing. Pure Kotlin, no android.* imports,
 * so it is testable on a JVM. It must be called off the main thread.
 */
class ImageProcessingEngine(private val profile: QualityProfile) {

    fun process(gray: GrayImage, regions: RegionMap, check: () -> Unit = {}): ProcessedImage {
        val w = gray.width
        val h = gray.height
        val levels = autoLevels(gray.data)
        check()

        val tone = gaussianBlur(levels, w, h, 1.6f)
        val smooth = gaussianBlur(levels, w, h, profile.blurSigma)
        check()

        // Sobel gradients
        val gx = FloatArray(w * h)
        val gy = FloatArray(w * h)
        val mag = FloatArray(w * h)
        var maxMag = 1e-6f
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val i = row + x
                val a = smooth[i - w - 1]
                val b = smooth[i - w]
                val c = smooth[i - w + 1]
                val d = smooth[i - 1]
                val f = smooth[i + 1]
                val g = smooth[i + w - 1]
                val hh = smooth[i + w]
                val k = smooth[i + w + 1]
                val sx = (c + 2f * f + k) - (a + 2f * d + g)
                val sy = (g + 2f * hh + k) - (a + 2f * b + c)
                gx[i] = sx
                gy[i] = sy
                val m = sqrt(sx * sx + sy * sy)
                mag[i] = m
                if (m > maxMag) maxMag = m
            }
            if (y % 64 == 0) check()
        }

        // Canny high threshold = percentile of gradient magnitude
        val bins = 2048
        val hist = IntArray(bins)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val b = min(bins - 1, (mag[y * w + x] / maxMag * (bins - 1)).toInt())
            hist[b]++
        }
        val target = ((w - 2) * (h - 2) * profile.edgePercentile).toInt()
        var acc = 0
        var hiBin = bins - 1
        for (b in 0 until bins) {
            acc += hist[b]
            if (acc >= target) {
                hiBin = b
                break
            }
        }
        val high = max(maxMag * 0.04f, hiBin / (bins - 1f) * maxMag)
        val low = high * profile.lowRatio

        // Non-maximum suppression + double threshold (class 2 = strong, 1 = weak)
        val cls = ByteArray(w * h)
        for (y in 1 until h - 1) {
            val ny = y / h.toFloat()
            for (x in 1 until w - 1) {
                val i = y * w + x
                val m = mag[i]
                if (m < low * 0.7f) continue
                val ax = abs(gx[i])
                val ay = abs(gy[i])
                val m1: Float
                val m2: Float
                if (ay <= ax * 0.41421357f) {
                    m1 = mag[i - 1]; m2 = mag[i + 1]
                } else if (ay >= ax * 2.4142137f) {
                    m1 = mag[i - w]; m2 = mag[i + w]
                } else if (gx[i] * gy[i] > 0f) {
                    m1 = mag[i - w - 1]; m2 = mag[i + w + 1]
                } else {
                    m1 = mag[i - w + 1]; m2 = mag[i + w - 1]
                }
                if (m < m1 || m < m2) continue
                val scale = regions.edgeThresholdScale(regions.weightAt(x / w.toFloat(), ny))
                if (m >= high * scale) cls[i] = 2 else if (m >= low * scale) cls[i] = 1
            }
            if (y % 64 == 0) check()
        }

        // Hysteresis: keep weak pixels connected to strong ones
        val edges = ByteArray(w * h)
        val stack = IntArray(w * h)
        var sp = 0
        for (i in cls.indices) {
            if (cls[i].toInt() == 2) {
                edges[i] = 1
                stack[sp++] = i
            }
        }
        while (sp > 0) {
            val i = stack[--sp]
            val x = i % w
            val y = i / w
            for (d in 0 until 8) {
                val nx = x + DX[d]
                val ny = y + DY[d]
                if (nx < 1 || ny < 1 || nx >= w - 1 || ny >= h - 1) continue
                val ni = ny * w + nx
                if (cls[ni].toInt() == 1 && edges[ni].toInt() == 0) {
                    edges[ni] = 1
                    stack[sp++] = ni
                }
            }
        }
        check()

        thin(edges, w, h, check)
        val chains = trace(edges, w, h, mag, high, check)
        return ProcessedImage(w, h, tone, chains)
    }

    // ---------------------------------------------------------------- helpers

    internal fun autoLevels(src: FloatArray): FloatArray {
        val hist = IntArray(256)
        for (v in src) hist[min(255, max(0, (v * 255f).toInt()))]++
        val n = src.size
        var acc = 0
        var lo = 0
        var hi = 255
        var gotLo = false
        for (b in 0 until 256) {
            acc += hist[b]
            if (!gotLo && acc >= n * 0.01f) {
                lo = b
                gotLo = true
            }
            if (acc >= n * 0.99f) {
                hi = b
                break
            }
        }
        val loF = lo / 255f
        val hiF = hi / 255f
        if (hiF - loF < 0.08f) return src.copyOf()
        val range = hiF - loF
        return FloatArray(n) { Geo.clamp((src[it] - loF) / range, 0f, 1f) }
    }

    internal fun gaussianBlur(src: FloatArray, w: Int, h: Int, sigma: Float): FloatArray {
        if (sigma < 0.05f) return src.copyOf()
        val r = max(1, ceil(sigma * 3f).toInt())
        val k = FloatArray(2 * r + 1)
        var sum = 0f
        for (i in -r..r) {
            val v = exp(-(i * i) / (2f * sigma * sigma))
            k[i + r] = v
            sum += v
        }
        for (i in k.indices) k[i] /= sum
        val tmp = FloatArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var s = 0f
                for (i in -r..r) {
                    val xx = min(w - 1, max(0, x + i))
                    s += src[row + xx] * k[i + r]
                }
                tmp[row + x] = s
            }
        }
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var s = 0f
                for (i in -r..r) {
                    val yy = min(h - 1, max(0, y + i))
                    s += tmp[yy * w + x] * k[i + r]
                }
                out[y * w + x] = s
            }
        }
        return out
    }

    /** Zhang-Suen thinning; border pixels are cleared first so neighbour reads stay in range. */
    internal fun thin(img: ByteArray, w: Int, h: Int, check: () -> Unit) {
        for (x in 0 until w) {
            img[x] = 0
            img[(h - 1) * w + x] = 0
        }
        for (y in 0 until h) {
            img[y * w] = 0
            img[y * w + w - 1] = 0
        }
        val clear = IntArray(w * h)
        var changed = true
        var rounds = 0
        while (changed && rounds < 40) {
            changed = false
            rounds++
            for (pass in 0..1) {
                var n = 0
                for (y in 1 until h - 1) {
                    val row = y * w
                    for (x in 1 until w - 1) {
                        val i = row + x
                        if (img[i].toInt() == 0) continue
                        val p2 = img[i - w].toInt()
                        val p3 = img[i - w + 1].toInt()
                        val p4 = img[i + 1].toInt()
                        val p5 = img[i + w + 1].toInt()
                        val p6 = img[i + w].toInt()
                        val p7 = img[i + w - 1].toInt()
                        val p8 = img[i - 1].toInt()
                        val p9 = img[i - w - 1].toInt()
                        val b = p2 + p3 + p4 + p5 + p6 + p7 + p8 + p9
                        if (b < 2 || b > 6) continue
                        var a = 0
                        if (p2 == 0 && p3 == 1) a++
                        if (p3 == 0 && p4 == 1) a++
                        if (p4 == 0 && p5 == 1) a++
                        if (p5 == 0 && p6 == 1) a++
                        if (p6 == 0 && p7 == 1) a++
                        if (p7 == 0 && p8 == 1) a++
                        if (p8 == 0 && p9 == 1) a++
                        if (p9 == 0 && p2 == 1) a++
                        if (a != 1) continue
                        if (pass == 0) {
                            if (p2 * p4 * p6 != 0 || p4 * p6 * p8 != 0) continue
                        } else {
                            if (p2 * p4 * p8 != 0 || p2 * p6 * p8 != 0) continue
                        }
                        clear[n++] = i
                    }
                }
                for (k in 0 until n) img[clear[k]] = 0
                if (n > 0) changed = true
                check()
            }
        }
    }

    /**
     * Walks the thinned edge map and returns long, direction-consistent pixel chains.
     * Chains start at end points first, so a line is traced as one stroke rather than many.
     */
    internal fun trace(
        edges: ByteArray,
        w: Int,
        h: Int,
        mag: FloatArray,
        high: Float,
        check: () -> Unit,
    ): List<EdgeChain> {
        val visited = BooleanArray(w * h)
        val chains = ArrayList<EdgeChain>()
        val buf = IntBuf()

        fun degree(i: Int): Int {
            val x = i % w
            val y = i / w
            var c = 0
            for (d in 0 until 8) {
                val nx = x + DX[d]
                val ny = y + DY[d]
                if (nx in 0 until w && ny in 0 until h && edges[ny * w + nx].toInt() != 0) c++
            }
            return c
        }

        fun walk(start: Int) {
            buf.clear()
            buf.add(start)
            visited[start] = true
            var cur = start
            var dirX = 0f
            var dirY = 0f
            while (true) {
                val cx = cur % w
                val cy = cur / w
                var best = -1
                var bestD = -1
                var bestScore = -1e9f
                for (d in 0 until 8) {
                    val nx = cx + DX[d]
                    val ny = cy + DY[d]
                    if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue
                    val ni = ny * w + nx
                    if (edges[ni].toInt() == 0 || visited[ni]) continue
                    val diag = DX[d] != 0 && DY[d] != 0
                    val score = if (dirX == 0f && dirY == 0f) {
                        if (diag) -0.1f else 0f
                    } else {
                        (DX[d] * dirX + DY[d] * dirY) / (if (diag) 1.4142f else 1f) - (if (diag) 0.02f else 0f)
                    }
                    if (score > bestScore) {
                        bestScore = score
                        best = ni
                        bestD = d
                    }
                }
                if (best < 0) break
                val firstStep = dirX == 0f && dirY == 0f
                dirX = if (firstStep) DX[bestD].toFloat() else 0.7f * dirX + 0.3f * DX[bestD]
                dirY = if (firstStep) DY[bestD].toFloat() else 0.7f * dirY + 0.3f * DY[bestD]
                visited[best] = true
                buf.add(best)
                cur = best
            }
            // Join to an already-drawn neighbour (junction or loop closure) so lines touch.
            var closed = false
            if (buf.size >= 4) {
                val cx = cur % w
                val cy = cur / w
                for (d in 0 until 8) {
                    val nx = cx + DX[d]
                    val ny = cy + DY[d]
                    if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue
                    val ni = ny * w + nx
                    if (edges[ni].toInt() == 0 || !visited[ni]) continue
                    if (ni == buf[buf.size - 2] || ni == buf[buf.size - 3] || ni == buf[buf.size - 4]) continue
                    if (ni == buf[0]) closed = true
                    buf.add(ni)
                    break
                }
            }
            if (buf.size < profile.minChainPx) return
            val xy = FloatArray(buf.size * 2)
            var strength = 0f
            for (k in 0 until buf.size) {
                val idx = buf[k]
                xy[k * 2] = (idx % w) + 0.5f
                xy[k * 2 + 1] = (idx / w) + 0.5f
                strength += mag[idx]
            }
            strength = Geo.clamp(strength / buf.size / (high * 2f), 0f, 1f)
            chains.add(EdgeChain(xy, closed, strength))
        }

        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val i = y * w + x
                if (edges[i].toInt() != 0 && !visited[i] && degree(i) == 1) walk(i)
            }
            if (y % 64 == 0) check()
        }
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val i = y * w + x
                if (edges[i].toInt() != 0 && !visited[i]) walk(i)
            }
            if (y % 64 == 0) check()
        }
        return chains
    }

    private class IntBuf {
        private var a = IntArray(256)
        var size = 0
            private set

        fun clear() {
            size = 0
        }

        fun add(v: Int) {
            if (size == a.size) a = a.copyOf(size * 2)
            a[size++] = v
        }

        operator fun get(i: Int): Int = a[i]
    }

    private companion object {
        val DX = intArrayOf(1, 1, 0, -1, -1, -1, 0, 1)
        val DY = intArrayOf(0, 1, 1, 1, 0, -1, -1, -1)
    }
}
