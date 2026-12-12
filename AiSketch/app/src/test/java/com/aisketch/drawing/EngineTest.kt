package com.aisketch.drawing

import com.aisketch.drawing.ai.AnalysisParser
import com.aisketch.drawing.engine.DrawingAnimationEngine
import com.aisketch.drawing.engine.DrawingSpeed
import com.aisketch.drawing.engine.GrayImage
import com.aisketch.drawing.engine.ImageProcessingEngine
import com.aisketch.drawing.engine.Layer
import com.aisketch.drawing.engine.QualityLevel
import com.aisketch.drawing.engine.QualityProfile
import com.aisketch.drawing.engine.RegionMap
import com.aisketch.drawing.engine.SegmentSink
import com.aisketch.drawing.engine.SketchCleanupEngine
import com.aisketch.drawing.engine.SketchGenerationException
import com.aisketch.drawing.engine.SketchPathGenerator
import com.aisketch.drawing.engine.SketchPlan
import com.aisketch.drawing.engine.StrokeKind
import kotlin.math.hypot
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class EngineTest {

    /** Dark disc + dark square outline on a light gradient: has clear edges and tonal areas. */
    private fun synthetic(w: Int = 320, h: Int = 240): GrayImage {
        val d = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var v = 0.85f - 0.1f * x / w
            val dx = x - w * 0.35f
            val dy = y - h * 0.5f
            if (sqrt(dx * dx + dy * dy) < h * 0.3f) v = 0.12f
            val inSq = x in (w * 0.6f).toInt()..(w * 0.9f).toInt() && y in (h * 0.25f).toInt()..(h * 0.75f).toInt()
            val inner = x in (w * 0.63f).toInt()..(w * 0.87f).toInt() && y in (h * 0.3f).toInt()..(h * 0.7f).toInt()
            if (inSq && !inner) v = 0.15f
            d[y * w + x] = v
        }
        return GrayImage(w, h, d)
    }

    private fun plan(level: QualityLevel = QualityLevel.MEDIUM, seed: Long = 7L): SketchPlan {
        val profile = QualityProfile.forLevel(level)
        val img = synthetic()
        val regions = RegionMap.centerPrior()
        val processed = ImageProcessingEngine(profile).process(img, regions)
        return SketchPathGenerator(profile).generate(processed, null, regions, seed)
    }

    private class Recorder : SegmentSink {
        var length = 0.0
        var segments = 0
        var minPressure = 1f
        var maxPressure = 0f
        val perKind = DoubleArray(8)
        override fun segment(kind: Int, x0: Float, y0: Float, x1: Float, y1: Float, pressure: Float) {
            val l = hypot(x1 - x0, y1 - y0).toDouble()
            length += l
            perKind[kind] += l
            segments++
            minPressure = minOf(minPressure, pressure)
            maxPressure = maxOf(maxPressure, pressure)
        }
        override fun penAt(x: Float, y: Float, down: Boolean) {}
    }

    @Test
    fun planHasStagedGroupsWithTemporaryLayerFirst() {
        val p = plan()
        assertTrue(p.strokes.isNotEmpty())
        val kinds = p.groups.map { it.kind }
        assertTrue(kinds.contains(StrokeKind.OUTLINE) && kinds.contains(StrokeKind.SHADE))
        // temp layer strokes come strictly before every final stroke
        val firstFinal = p.strokes.indexOfFirst { it.layer == Layer.FINAL }
        assertTrue(p.strokes.drop(firstFinal).none { it.layer == Layer.TEMP })
        assertTrue(p.tempStrokes.isNotEmpty())
        // every coordinate stays on the page
        for (s in p.strokes) {
            var i = 0
            while (i < s.xy.size) {
                assertTrue(s.xy[i] > -20f && s.xy[i] < p.width + 20f && s.xy[i + 1] > -20f && s.xy[i + 1] < p.height + 20f)
                i += 2
            }
        }
    }

    @Test
    fun sameInputGivesSameDrawing() {
        val a = plan(seed = 99)
        val b = plan(seed = 99)
        assertEquals(a.strokes.size, b.strokes.size)
        assertEquals(a.totalLength, b.totalLength, 0.01f)
    }

    @Test
    fun animationDrawsEveryPieceExactlyOnce() {
        val p = plan()
        val e = DrawingAnimationEngine(p, DrawingSpeed.FAST)
        val rec = Recorder()
        var frames = 0
        var last = 0f
        while (!e.finished && frames < 100_000) {
            e.advance(16.7f, rec)
            assertTrue("progress went backwards", e.progress >= last)
            last = e.progress
            frames++
        }
        assertTrue(e.finished)
        assertEquals(1f, e.progress, 0f)
        // emitted length == plan length: nothing skipped, nothing drawn twice
        assertEquals(p.totalLength.toDouble(), rec.length, p.totalLength * 0.002)
        assertTrue(rec.minPressure > 0f && rec.maxPressure <= 1f)
    }

    @Test
    fun speedSettingsChangeDuration() {
        val p = plan()
        val slow = DrawingAnimationEngine(p, DrawingSpeed.SLOW).estimatedSeconds
        val med = DrawingAnimationEngine(p, DrawingSpeed.MEDIUM).estimatedSeconds
        val fast = DrawingAnimationEngine(p, DrawingSpeed.FAST).estimatedSeconds
        assertTrue("slow $slow > medium $med > fast $fast", slow > med && med > fast)
    }

    @Test
    fun longStallsDoNotJump() {
        val p = plan()
        val e = DrawingAnimationEngine(p, DrawingSpeed.MEDIUM)
        val rec = Recorder()
        e.advance(60_000f, rec) // an app that was backgrounded for a minute
        assertTrue("progress ${e.progress}", e.progress < 0.05f)
    }

    @Test
    fun replayReproducesWhatWasDrawn() {
        val p = plan()
        val e = DrawingAnimationEngine(p, DrawingSpeed.FAST)
        val live = Recorder()
        while (e.progress < 0.5f) e.advance(16.7f, live)
        val again = Recorder()
        e.replay(again)
        assertEquals(live.length, again.length, live.length * 0.002 + 1.0)
    }

    @Test
    fun pausingIsJustNotAdvancing_resetRestarts() {
        val p = plan()
        val e = DrawingAnimationEngine(p, DrawingSpeed.FAST)
        val rec = Recorder()
        while (e.progress < 0.3f) e.advance(16.7f, rec)
        val frozen = e.progress
        assertEquals(frozen, e.progress, 0f)
        e.reset()
        assertEquals(0f, e.progress, 0f)
        assertFalse(e.finished)
        val rec2 = Recorder()
        while (!e.finished) e.advance(16.7f, rec2)
        assertEquals(p.totalLength.toDouble(), rec2.length, p.totalLength * 0.002)
    }

    @Test
    fun cleanupRemovesOnlyTheTemporaryLayerAndIsGradual() {
        val c = SketchCleanupEngine(true)
        var prev = 0f
        var maxStep = 0f
        var progress = 0f
        // drawing phase: nothing happens before the threshold
        while (progress < 0.78f) {
            c.update(16.7f, progress, false)
            assertEquals(0f, c.level, 0f)
            progress += 0.002f
        }
        while (progress < 1f) {
            val l = c.update(16.7f, progress, false)
            assertTrue(l >= prev)
            maxStep = maxOf(maxStep, l - prev)
            prev = l
            progress += 0.0005f
        }
        assertTrue("not finished erasing before completion", c.level < 1f)
        var frames = 0
        while (c.isAnimating(1f, true) && frames++ < 5000) {
            val l = c.update(16.7f, 1f, true)
            maxStep = maxOf(maxStep, l - prev)
            prev = l
        }
        assertEquals(1f, c.level, 0.001f)
        assertTrue("fade is smooth (max step $maxStep)", maxStep < 0.01f)
        for (seed in 0 until 200) assertEquals(0f, SketchCleanupEngine.strokeAlpha(1f, seed), 0.0001f)
        for (seed in 0 until 200) assertEquals(1f, SketchCleanupEngine.strokeAlpha(0f, seed), 0.0001f)
    }

    @Test
    fun cleanupOffLeavesEverything() {
        val c = SketchCleanupEngine(false)
        c.update(16.7f, 1f, true)
        assertEquals(0f, c.level, 0f)
        assertEquals(1f, c.strokeAlpha(5), 0f)
        // toggling on later fades smoothly rather than snapping
        c.enabled = true
        val l = c.update(16.7f, 1f, true)
        assertTrue(l in 0.0001f..0.01f)
        c.enabled = false
        for (i in 0..600) c.update(16.7f, 1f, true)
        assertEquals(0f, c.level, 0.0001f)
    }

    @Test
    fun flatImageGivesFriendlyError() {
        val profile = QualityProfile.forLevel(QualityLevel.LOW)
        val flat = GrayImage(200, 150, FloatArray(200 * 150) { 0.9f })
        val regions = RegionMap.centerPrior()
        val processed = ImageProcessingEngine(profile).process(flat, regions)
        try {
            SketchPathGenerator(profile).generate(processed, null, regions, 1L)
            fail("expected SketchGenerationException")
        } catch (e: SketchGenerationException) {
            assertTrue(e.message!!.contains("too little detail"))
        }
    }

    @Test
    fun cancellationStopsProcessing() {
        val profile = QualityProfile.forLevel(QualityLevel.HIGH)
        class Stop : RuntimeException()
        try {
            ImageProcessingEngine(profile).process(synthetic(1000, 800), RegionMap.centerPrior()) { throw Stop() }
            fail("not cancelled")
        } catch (e: Stop) {
            // expected
        }
    }

    @Test
    fun aiRegionsGuideTheDrawing() {
        val analysis = AnalysisParser.parse(
            """{"subject":"disc","complexity":"medium","background_detail":"none","regions":[
              {"label":"disc","importance":5,"detail_level":"high","box_2d":[200,100,800,600],"outline":[[200,350],[500,100],[800,350],[500,600]],"draw_order":1}]}""",
        )
        val profile = QualityProfile.forLevel(QualityLevel.MEDIUM)
        val regions = RegionMap.fromAnalysis(analysis)
        val processed = ImageProcessingEngine(profile).process(synthetic(), regions)
        val p = SketchPathGenerator(profile).generate(processed, analysis, regions, 3L)
        assertTrue(p.aiGuided)
        assertTrue(p.groups.any { it.kind == StrokeKind.GUIDE })
        assertTrue(p.groups.any { it.kind == StrokeKind.CONSTRUCTION })
    }

    @Test
    fun allQualityLevelsProduceDrawings() {
        for (q in QualityLevel.values()) assertTrue(plan(q).strokes.isNotEmpty())
    }
}
