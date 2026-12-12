package com.aisketch.drawing.engine

import com.aisketch.drawing.ai.AiAnalysis
import com.aisketch.drawing.ai.Complexity
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class SketchGenerationException(message: String) : Exception(message)

/**
 * Turns traced edges, tone and (optionally) Gemini's analysis into an ordered [SketchPlan]:
 *
 *  1. GUIDE         faint placement boxes (temporary layer)
 *  2. CONSTRUCTION  loose blocking-in of the main shapes (temporary layer)
 *  3. OUTLINE       refined main contours
 *  4. DETAIL        remaining contours / fine detail
 *  5. SHADE         tonal hatching
 *
 * Pure Kotlin; call from a background thread.
 */
class SketchPathGenerator(private val profile: QualityProfile) {

    private class Cand(
        val xy: FloatArray,
        val length: Float,
        val strength: Float,
        val region: Int,
        val score: Float,
    ) {
        val sx get() = xy[0]
        val sy get() = xy[1]
        val ex get() = xy[xy.size - 2]
        val ey get() = xy[xy.size - 1]
        fun reversed() = Cand(Geo.reversed(xy), length, strength, region, score)
    }

    fun generate(
        img: ProcessedImage,
        analysis: AiAnalysis?,
        regions: RegionMap,
        seed: Long,
        check: () -> Unit = {},
    ): SketchPlan {
        val w = img.width
        val h = img.height
        val diag = hypot(w.toFloat(), h.toFloat())
        val rng = Rng(seed)
        val sizeScale = max(w, h) / 768f

        // ---- 1. candidate contour strokes -------------------------------------------------
        var cands = ArrayList<Cand>()
        for (chain in img.chains) {
            var p = Geo.smoothAverage(chain.xy, 2, chain.closed)
            p = Geo.simplify(p, profile.simplifyEps)
            p = Geo.chaikin(p, 2, chain.closed)
            p = Geo.resample(p, profile.resampleStep)
            val len = Geo.polyLength(p)
            val mid = (p.size / 4) * 2
            val nx = p[mid] / w
            val ny = p[mid + 1] / h
            val weight = regions.weightAt(nx, ny)
            if (len < profile.minStrokeLen * regions.lengthScale(weight)) continue
            val score = len * (0.5f + chain.strength) * (0.6f + weight)
            cands.add(Cand(p, len, chain.strength, regions.regionAt(nx, ny), score))
        }
        check()
        if (cands.size > profile.maxEdgeStrokes) {
            cands = ArrayList(cands.sortedByDescending { it.score }.take(profile.maxEdgeStrokes))
        }

        // ---- 2. split into main outlines vs. details -----------------------------------------
        val ranked = cands.sortedByDescending { it.score }
        val outlineCount = (ranked.size * 0.2f).toInt().coerceIn(min(6, ranked.size), 60)
        val outlineSet = HashSet<Cand>()
        for ((i, c) in ranked.withIndex()) {
            if (i < outlineCount && c.length >= diag * 0.05f) outlineSet.add(c)
        }
        val outlineCands = cands.filter { it in outlineSet }
        val detailCands = cands.filter { it !in outlineSet }

        // ---- 3. order: AI draw order first, then nearest-neighbour ----------------------------
        var penX = w / 2f
        var penY = h / 2f
        val outlineOrdered = orderByRegion(outlineCands, analysis, penX, penY, longestFirst = true)
        if (outlineOrdered.isNotEmpty()) {
            penX = outlineOrdered.last().ex
            penY = outlineOrdered.last().ey
        }
        val detailOrdered = orderByRegion(detailCands, analysis, penX, penY, longestFirst = false)
        check()

        val wobbleAmp = 0.45f * sizeScale
        val outlineStrokes = outlineOrdered.mapIndexed { i, c ->
            val s = rng.nextLong().toInt() xor i
            Stroke(
                StrokeKind.OUTLINE,
                Geo.wobble(c.xy, wobbleAmp, 34f * sizeScale, s),
                darkness = 0.72f + 0.28f * c.strength,
                widthScale = 1.0f + 0.3f * c.strength,
                seed = s,
            )
        }
        val detailStrokes = detailOrdered.mapIndexed { i, c ->
            val s = rng.nextLong().toInt() xor (i * 31)
            Stroke(
                StrokeKind.DETAIL,
                Geo.wobble(c.xy, wobbleAmp * 0.8f, 26f * sizeScale, s),
                darkness = 0.48f + 0.38f * c.strength,
                widthScale = 0.85f,
                seed = s,
            )
        }

        // ---- 4. temporary construction layer ---------------------------------------------------
        val guideStrokes = buildGuides(w, h, analysis, outlineCands, rng, sizeScale)
        val constructionStrokes = buildConstruction(w, h, analysis, outlineCands, diag, rng, sizeScale)
        check()

        // ---- 5. tonal shading ----------------------------------------------------------------
        val shadeStrokes = buildHatching(img, regions, analysis, rng, sizeScale, check)

        val groups = ArrayList<StrokeGroup>()
        fun add(name: String, kind: StrokeKind, list: List<Stroke>, speed: Float) {
            if (list.isNotEmpty()) groups.add(StrokeGroup(name, kind, list, speed))
        }
        add("Placement guides", StrokeKind.GUIDE, guideStrokes, 1.6f)
        add("Rough construction", StrokeKind.CONSTRUCTION, constructionStrokes, 1.4f)
        add("Main contours", StrokeKind.OUTLINE, outlineStrokes, 1.0f)
        add("Fine details", StrokeKind.DETAIL, detailStrokes, 1.1f)
        add("Tonal shading", StrokeKind.SHADE, shadeStrokes, 1.6f)

        val finalCount = outlineStrokes.size + detailStrokes.size + shadeStrokes.size
        if (finalCount == 0) {
            throw SketchGenerationException("The image has too little detail to sketch.")
        }
        return SketchPlan(w, h, groups, aiGuided = analysis != null)
    }

    // ------------------------------------------------------------------------------ ordering

    private fun orderByRegion(
        list: List<Cand>,
        analysis: AiAnalysis?,
        startX: Float,
        startY: Float,
        longestFirst: Boolean,
    ): List<Cand> {
        if (list.isEmpty()) return list
        val buckets = HashMap<Int, ArrayList<Cand>>()
        val bgRank = analysis?.regions?.size ?: 0
        for (c in list) {
            val rank = if (analysis != null && c.region >= 0) c.region else bgRank
            buckets.getOrPut(rank) { ArrayList() }.add(c)
        }
        val out = ArrayList<Cand>(list.size)
        var px = startX
        var py = startY
        for (rank in buckets.keys.sorted()) {
            val ordered = nearestOrder(buckets.getValue(rank), px, py, longestFirst)
            out.addAll(ordered)
            if (ordered.isNotEmpty()) {
                px = ordered.last().ex
                py = ordered.last().ey
            }
        }
        return out
    }

    /** Greedy nearest-neighbour ordering; a stroke may be flipped so the pencil travels less. */
    private fun nearestOrder(items: List<Cand>, startX: Float, startY: Float, longestFirst: Boolean): List<Cand> {
        val n = items.size
        val used = BooleanArray(n)
        val out = ArrayList<Cand>(n)
        var cx = startX
        var cy = startY
        for (step in 0 until n) {
            var best = -1
            var bestRev = false
            if (step == 0 && longestFirst) {
                var bl = -1f
                for (i in 0 until n) if (items[i].length > bl) {
                    bl = items[i].length
                    best = i
                }
            } else {
                var bd = Float.MAX_VALUE
                for (i in 0 until n) {
                    if (used[i]) continue
                    val c = items[i]
                    val d1 = (c.sx - cx) * (c.sx - cx) + (c.sy - cy) * (c.sy - cy)
                    val d2 = (c.ex - cx) * (c.ex - cx) + (c.ey - cy) * (c.ey - cy)
                    if (d1 < bd) {
                        bd = d1; best = i; bestRev = false
                    }
                    if (d2 < bd) {
                        bd = d2; best = i; bestRev = true
                    }
                }
            }
            used[best] = true
            val chosen = if (bestRev) items[best].reversed() else items[best]
            out.add(chosen)
            cx = chosen.ex
            cy = chosen.ey
        }
        return out
    }

    // ------------------------------------------------------------------- temporary layer

    private fun jitter(p: FloatArray, amount: Float, rng: Rng): FloatArray {
        val out = p.copyOf()
        for (i in out.indices) out[i] += rng.gaussian() * amount
        return out
    }

    /** Extends both ends slightly past the stroke, like a loose construction line. */
    private fun overshoot(p: FloatArray, amount: Float): FloatArray {
        val n = p.size / 2
        if (n < 2 || amount <= 0f) return p
        val out = p.copyOf()
        fun extend(ai: Int, bi: Int) { // move point bi away from ai
            val dx = out[bi * 2] - out[ai * 2]
            val dy = out[bi * 2 + 1] - out[ai * 2 + 1]
            val l = hypot(dx, dy)
            if (l > 1e-4f) {
                out[bi * 2] += dx / l * amount
                out[bi * 2 + 1] += dy / l * amount
            }
        }
        extend(1, 0)
        extend(n - 2, n - 1)
        return out
    }

    private fun roughStroke(kind: StrokeKind, p: FloatArray, darkness: Float, rng: Rng, step: Float): Stroke {
        val sampled = Geo.resample(p, step)
        return Stroke(kind, sampled, darkness, 0.85f, rng.nextLong().toInt())
    }

    private fun buildGuides(
        w: Int,
        h: Int,
        analysis: AiAnalysis?,
        outlines: List<Cand>,
        rng: Rng,
        sizeScale: Float,
    ): List<Stroke> {
        data class Box(val x0: Float, val y0: Float, val x1: Float, val y1: Float)

        val boxes = ArrayList<Box>()
        if (analysis != null) {
            analysis.regions
                .filter { it.importance >= 3 }
                .sortedByDescending { it.importance * 10f + it.area }
                .take(4)
                .forEach { boxes.add(Box(it.x0 * w, it.y0 * h, it.x1 * w, it.y1 * h)) }
        }
        if (boxes.isEmpty() && outlines.isNotEmpty()) {
            var x0 = Float.MAX_VALUE
            var y0 = Float.MAX_VALUE
            var x1 = 0f
            var y1 = 0f
            for (c in outlines) {
                var i = 0
                while (i < c.xy.size) {
                    x0 = min(x0, c.xy[i]); x1 = max(x1, c.xy[i])
                    y0 = min(y0, c.xy[i + 1]); y1 = max(y1, c.xy[i + 1])
                    i += 2
                }
            }
            boxes.add(Box(max(0f, x0 - w * 0.02f), max(0f, y0 - h * 0.02f), min(w.toFloat(), x1 + w * 0.02f), min(h.toFloat(), y1 + h * 0.02f)))
        }
        val out = ArrayList<Stroke>()
        val jit = 1.1f * sizeScale
        val over = 7f * sizeScale
        val step = profile.resampleStep * 2.2f
        for (b in boxes) {
            val corners = arrayOf(
                floatArrayOf(b.x0, b.y0, b.x1, b.y0),
                floatArrayOf(b.x1, b.y0, b.x1, b.y1),
                floatArrayOf(b.x1, b.y1, b.x0, b.y1),
                floatArrayOf(b.x0, b.y1, b.x0, b.y0),
            )
            for (side in corners) {
                if (hypot(side[2] - side[0], side[3] - side[1]) < 6f) continue
                val p = overshoot(jitter(side, jit, rng), over)
                out.add(roughStroke(StrokeKind.GUIDE, p, 0.30f, rng, step))
            }
        }
        return out
    }

    private fun buildConstruction(
        w: Int,
        h: Int,
        analysis: AiAnalysis?,
        outlines: List<Cand>,
        diag: Float,
        rng: Rng,
        sizeScale: Float,
    ): List<Stroke> {
        val out = ArrayList<Stroke>()
        val step = profile.resampleStep * 2.0f
        val jit = diag * 0.0022f

        // Gemini's outlines: the model's own idea of each object's silhouette.
        if (analysis != null) {
            for (r in analysis.regions.filter { it.outline.size >= 4 && it.importance >= 2 }.take(6)) {
                val pts = FloatArray(r.outline.size * 2 + 2)
                for ((i, pt) in r.outline.withIndex()) {
                    pts[i * 2] = pt.x * w
                    pts[i * 2 + 1] = pt.y * h
                }
                pts[pts.size - 2] = pts[0]
                pts[pts.size - 1] = pts[1]
                val smooth = Geo.chaikin(pts, 1, closed = false)
                out.add(roughStroke(StrokeKind.CONSTRUCTION, overshoot(jitter(smooth, jit * 1.5f, rng), 3f * sizeScale), 0.36f, rng, step))
            }
        }

        // Loose, angular blocking-in of the longest real contours.
        val longest = outlines.sortedByDescending { it.length }.take(profile.constructionCount)
        for (c in longest) {
            val rough = Geo.simplify(c.xy, max(3f * sizeScale, diag * 0.006f))
            if (rough.size < 4) continue
            val first = overshoot(jitter(rough, jit, rng), 4f * sizeScale)
            out.add(roughStroke(StrokeKind.CONSTRUCTION, first, 0.40f, rng, step))
            if (c.length > diag * 0.25f) {
                val second = overshoot(jitter(rough, jit * 1.6f, rng), 2f * sizeScale)
                out.add(roughStroke(StrokeKind.CONSTRUCTION, second, 0.30f, rng, step))
            }
        }
        // Natural order for the pencil: nearest neighbour from the centre.
        return orderStrokes(out, w / 2f, h / 2f)
    }

    private fun orderStrokes(strokes: List<Stroke>, sx: Float, sy: Float): List<Stroke> {
        val n = strokes.size
        val used = BooleanArray(n)
        val out = ArrayList<Stroke>(n)
        var cx = sx
        var cy = sy
        for (step in 0 until n) {
            var best = -1
            var rev = false
            var bd = Float.MAX_VALUE
            for (i in 0 until n) {
                if (used[i]) continue
                val s = strokes[i]
                val d1 = (s.startX - cx) * (s.startX - cx) + (s.startY - cy) * (s.startY - cy)
                val d2 = (s.endX - cx) * (s.endX - cx) + (s.endY - cy) * (s.endY - cy)
                if (d1 < bd) { bd = d1; best = i; rev = false }
                if (d2 < bd) { bd = d2; best = i; rev = true }
            }
            used[best] = true
            val s = strokes[best]
            val chosen = if (rev) Stroke(s.kind, Geo.reversed(s.xy), s.darkness, s.widthScale, s.seed) else s
            out.add(chosen)
            cx = chosen.endX
            cy = chosen.endY
        }
        return out
    }

    // --------------------------------------------------------------------------- hatching

    private class HatchLevel(val threshold: Float, val angle: Float, val spacingMul: Float, val darkMul: Float)

    private class RawHatch(
        val xy: FloatArray,
        val tile: Int,
        val level: Int,
        val line: Int,
        val darkness: Float,
    )

    private fun buildHatching(
        img: ProcessedImage,
        regions: RegionMap,
        analysis: AiAnalysis?,
        rng: Rng,
        sizeScale: Float,
        check: () -> Unit,
    ): List<Stroke> {
        val allLevels = listOf(
            HatchLevel(0.50f, -45f, 1.00f, 0.80f),
            HatchLevel(0.36f, 40f, 1.05f, 0.95f),
            HatchLevel(0.24f, 8f, 0.95f, 1.05f),
            HatchLevel(0.13f, 78f, 0.85f, 1.15f),
        )
        var levelCount = profile.hatchLevels
        var spacingScale = 1f
        when (analysis?.complexity) {
            Complexity.LOW -> { levelCount = max(1, levelCount - 1); spacingScale = 1.2f }
            Complexity.HIGH -> spacingScale = 0.92f
            else -> {}
        }
        val levels = allLevels.take(levelCount)

        var raw: List<RawHatch> = emptyList()
        for (attempt in 0 until 5) {
            raw = hatchPass(img, regions, levels, profile.hatchSpacing * spacingScale, rng.nextLong(), sizeScale, check)
            if (raw.size <= profile.maxHatchStrokes) break
            spacingScale *= max(1.12f, sqrt(raw.size.toFloat() / profile.maxHatchStrokes))
        }
        if (raw.size > profile.maxHatchStrokes) raw = raw.take(profile.maxHatchStrokes)

        val sorted = raw.sortedWith(compareBy<RawHatch>({ it.tile }, { it.level }, { it.line }))
        return sorted.map { r ->
            val xy = if (r.line % 2 == 1) Geo.reversed(r.xy) else r.xy
            Stroke(StrokeKind.SHADE, xy, r.darkness, 0.8f, rng.nextLong().toInt())
        }
    }

    private fun hatchPass(
        img: ProcessedImage,
        regions: RegionMap,
        levels: List<HatchLevel>,
        baseSpacing: Float,
        seed: Long,
        sizeScale: Float,
        check: () -> Unit,
    ): List<RawHatch> {
        val rng = Rng(seed)
        val w = img.width
        val h = img.height
        val tone = img.tone
        val cx = w / 2f
        val cy = h / 2f
        val radius = hypot(w.toFloat(), h.toFloat()) / 2f
        val tileCols = 9
        val tileW = w / tileCols.toFloat()
        val tileH = tileW
        val tileRows = max(1, ceilDiv(h, tileH))
        val out = ArrayList<RawHatch>()
        val gapTol = 2.5f * sizeScale
        val minRun = 7f * sizeScale

        for ((li, level) in levels.withIndex()) {
            val spacing = baseSpacing * level.spacingMul
            var line = 0
            var d = -radius
            while (d <= radius) {
                val dd = d + rng.range(-0.25f, 0.25f) * spacing
                val ang = level.angle + rng.gaussian() * 1.4f
                val ux = Geo.unitX(ang)
                val uy = Geo.unitY(ang)
                val nx = -uy
                val ny = ux
                val bx = cx + nx * dd
                val by = cy + ny * dd

                var inRun = false
                var runStart = 0f
                var lastDark = 0f
                var sum = 0f
                var cnt = 0
                var t = -radius
                while (t <= radius + 1f) {
                    val x = bx + ux * t
                    val y = by + uy * t
                    val xi = x.toInt()
                    val yi = y.toInt()
                    var dark = false
                    var v = 1f
                    if (x >= 0f && y >= 0f && xi < w && yi < h) {
                        v = tone[yi * w + xi]
                        val thr = level.threshold * regions.hatchScale(regions.weightAt(x / w, y / h))
                        dark = v < thr
                    }
                    if (dark) {
                        if (!inRun) {
                            inRun = true
                            runStart = t
                            sum = 0f
                            cnt = 0
                        }
                        lastDark = t
                        sum += v
                        cnt++
                    } else if (inRun && t - lastDark > gapTol) {
                        emitRun(out, bx, by, ux, uy, runStart, lastDark, sum / max(1, cnt), level, li, line, tileW, tileH, tileCols, tileRows, minRun, sizeScale, rng)
                        inRun = false
                    }
                    t += 1f
                }
                if (inRun) {
                    emitRun(out, bx, by, ux, uy, runStart, lastDark, sum / max(1, cnt), level, li, line, tileW, tileH, tileCols, tileRows, minRun, sizeScale, rng)
                }
                d += spacing
                line++
                if (line % 24 == 0) check()
            }
        }
        return out
    }

    private fun ceilDiv(h: Int, tile: Float): Int = floor(h / tile).toInt() + 1

    @Suppress("LongParameterList")
    private fun emitRun(
        out: MutableList<RawHatch>,
        bx: Float, by: Float, ux: Float, uy: Float,
        t0: Float, t1: Float, meanTone: Float,
        level: HatchLevel, li: Int, line: Int,
        tileW: Float, tileH: Float, tileCols: Int, tileRows: Int,
        minRun: Float, sizeScale: Float, rng: Rng,
    ) {
        val total = t1 - t0
        if (total < minRun) return
        val darkness = Geo.clamp((0.20f + 0.55f * (level.threshold - meanTone) / level.threshold) * level.darkMul, 0.18f, 0.78f)
        // Hand-length pieces, not one machine-straight line across the whole picture.
        var a = t0
        while (a < t1) {
            val pieceLen = rng.range(38f, 100f) * sizeScale
            var b = min(t1, a + pieceLen)
            if (t1 - b < minRun * 0.8f) b = t1
            if (b - a >= minRun * 0.8f) {
                val inA = rng.range(0f, 1.6f) * sizeScale
                val inB = rng.range(0f, 1.6f) * sizeScale
                val ta = a + inA
                val tb = b - inB
                if (tb - ta > 3f) {
                    val bow = (tb - ta) * rng.range(-0.012f, 0.012f)
                    val mx = bx + ux * (ta + tb) / 2f - uy * bow
                    val my = by + uy * (ta + tb) / 2f + ux * bow
                    val xy = floatArrayOf(
                        bx + ux * ta, by + uy * ta,
                        mx, my,
                        bx + ux * tb, by + uy * tb,
                    )
                    val col = min(tileCols - 1, max(0, (mx / tileW).toInt()))
                    val row = min(tileRows - 1, max(0, (my / tileH).toInt()))
                    val serp = if (row % 2 == 0) col else tileCols - 1 - col
                    out.add(RawHatch(xy, row * tileCols + serp, li, line, darkness))
                }
            }
            a = b
        }
    }
}
