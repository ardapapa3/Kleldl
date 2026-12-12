package com.aisketch.drawing.draw

import android.content.Context
import android.net.Uri
import android.view.Choreographer
import com.aisketch.drawing.ai.AiAnalysis
import com.aisketch.drawing.ai.AnalysisOutcome
import com.aisketch.drawing.ai.ImageAnalysisManager
import com.aisketch.drawing.engine.DrawingAnimationEngine
import com.aisketch.drawing.engine.ImageProcessingEngine
import com.aisketch.drawing.engine.QualityProfile
import com.aisketch.drawing.engine.RegionMap
import com.aisketch.drawing.engine.SegmentSink
import com.aisketch.drawing.engine.SketchCleanupEngine
import com.aisketch.drawing.engine.SketchGenerationException
import com.aisketch.drawing.engine.SketchPathGenerator
import com.aisketch.drawing.engine.SketchPlan
import com.aisketch.drawing.image.ImageLoadException
import com.aisketch.drawing.image.ImagePickerManager
import com.aisketch.drawing.security.ApiKeyManager
import com.aisketch.drawing.settings.SettingsManager
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The drawing engine's state machine (spec section 10). */
enum class Stage(val label: String) {
    IDLE("Ready"),
    IMAGE_LOADING("Stage 1/7 · Loading image"),
    AI_ANALYSIS("Stage 2/7 · AI analysis"),
    IMAGE_PROCESSING("Stage 3/7 · Image processing"),
    PATH_ORGANIZATION("Stage 4/7 · Organizing paths"),
    SKETCH_ANIMATION("Stage 5/7 · Drawing"),
    CLEANUP("Stage 6/7 · Cleaning up sketch lines"),
    COMPLETED("Stage 7/7 · Completed"),
    ERROR("Error"),
}

data class DrawingUiState(
    val stage: Stage = Stage.IDLE,
    val paused: Boolean = false,
    /** 0..1 progress of the drawing animation. */
    val progress: Float = 0f,
    /** Information about the AI step ("Gemini sees…" or why the local fallback is used). */
    val notice: String? = null,
    val noticeIsWarning: Boolean = false,
    val error: String? = null,
    val hasScene: Boolean = false,
    val canRestart: Boolean = false,
    /** Whether the white drawing page should be showing (overlay service / activity follow this). */
    val pageVisible: Boolean = false,
) {
    val isPreparing: Boolean
        get() = stage == Stage.IMAGE_LOADING || stage == Stage.AI_ANALYSIS ||
            stage == Stage.IMAGE_PROCESSING || stage == Stage.PATH_ORGANIZATION
    val isDrawing: Boolean get() = stage == Stage.SKETCH_ANIMATION || stage == Stage.CLEANUP
}

/** A surface that shows the drawing (overlay page or in-app canvas). */
interface CanvasTarget : SegmentSink {
    /** New drawing (non-null) or cleared page (null): reset layers. */
    fun onSceneChanged(plan: SketchPlan?)

    /** 0 = temporary sketch layer fully visible .. 1 = erased. */
    fun onCleanupLevel(level: Float)

    fun requestRedraw()
}

/**
 * Owns the whole image-to-drawing pipeline and the animation clock. All public functions must be
 * called on the main thread. Heavy work (decoding, edge detection, path generation) runs on
 * background dispatchers and is cancellable.
 *
 * Because the controller (not a view) drives the animation, any number of canvases can be attached,
 * and the drawing pauses by itself while none is visible.
 */
class DrawingController(
    private val app: Context,
    private val settings: SettingsManager,
    private val keys: ApiKeyManager,
    private val analysis: ImageAnalysisManager,
    private val images: ImagePickerManager,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(DrawingUiState())
    val state: StateFlow<DrawingUiState> = _state.asStateFlow()

    private val canvases = ArrayList<CanvasTarget>()
    private var plan: SketchPlan? = null
    private var engine: DrawingAnimationEngine? = null
    private val cleanup = SketchCleanupEngine(settings.current.autoCleanup)
    private var job: Job? = null

    /**
     * True while the in-app drawing screen is in front. The floating white page then stays hidden,
     * so the same drawing is never shown twice.
     */
    var inAppScreenVisible: Boolean = false

    private fun wantPage(previous: Boolean): Boolean = if (inAppScreenVisible) previous else true

    private var frameScheduled = false
    private var loopActive = false
    private var lastFrameNanos = 0L

    init {
        if (settings.drawingInProgress && images.hasCachedSource()) {
            _state.value = DrawingUiState(
                canRestart = true,
                notice = "The previous drawing was interrupted. Tap Restart to draw it again.",
                noticeIsWarning = true,
            )
        } else {
            settings.drawingInProgress = false
        }
        scope.launch {
            settings.state.collect { s ->
                cleanup.enabled = s.autoCleanup
                engine?.speed = s.speed
                ensureFrames()
            }
        }
    }

    /** Fans every pencil movement out to all attached canvases. */
    private val mux = object : SegmentSink {
        override fun segment(kind: Int, x0: Float, y0: Float, x1: Float, y1: Float, pressure: Float) {
            for (c in canvases) c.segment(kind, x0, y0, x1, y1, pressure)
        }

        override fun penAt(x: Float, y: Float, down: Boolean) {
            for (c in canvases) c.penAt(x, y, down)
        }
    }

    // ------------------------------------------------------------------ canvases

    fun attachCanvas(canvas: CanvasTarget) {
        if (canvas in canvases) return
        canvases.add(canvas)
        canvas.onSceneChanged(plan)
        engine?.replay(canvas)
        canvas.onCleanupLevel(cleanup.level)
        canvas.requestRedraw()
        ensureFrames()
    }

    /** Re-sends the current drawing to [canvas], e.g. after it was resized and lost its bitmaps. */
    fun resyncCanvas(canvas: CanvasTarget) {
        canvas.onSceneChanged(plan)
        engine?.replay(canvas)
        canvas.onCleanupLevel(cleanup.level)
        canvas.requestRedraw()
    }

    fun detachCanvas(canvas: CanvasTarget) {
        canvases.remove(canvas)
    }

    fun setPageVisible(visible: Boolean) {
        _state.update { it.copy(pageVisible = visible) }
        if (visible) ensureFrames()
    }

    // ------------------------------------------------------------------ user commands

    /** Called by the picker activity: copies the image into the cache, then starts the pipeline. */
    suspend fun importPickedImage(uri: Uri) {
        job?.cancel()
        _state.update {
            it.copy(stage = Stage.IMAGE_LOADING, error = null, notice = null, pageVisible = wantPage(it.pageVisible))
        }
        try {
            val file = images.importFromUri(uri)
            runPipeline(file, cachedAnalysisJson = null)
        } catch (e: ImageLoadException) {
            fail(e.userMessage)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail("The image could not be imported.")
        }
    }

    fun pause() {
        if (_state.value.isDrawing && engine != null) {
            _state.update { it.copy(paused = true) }
        }
    }

    fun resume() {
        if (_state.value.paused) {
            _state.update { it.copy(paused = false) }
            ensureFrames()
        }
    }

    fun restart() {
        val p = plan
        if (p != null) {
            job?.cancel()
            startAnimation(p, notice = _state.value.notice, warning = _state.value.noticeIsWarning)
        } else if (images.hasCachedSource()) {
            runPipeline(images.cachedSource(), images.cachedAnalysisJson())
        }
    }

    fun clear() {
        job?.cancel()
        job = null
        plan = null
        engine = null
        cleanup.reset()
        for (c in canvases) {
            c.onSceneChanged(null)
            c.requestRedraw()
        }
        settings.drawingInProgress = false
        images.clearCache()
        _state.update {
            DrawingUiState(pageVisible = it.pageVisible, notice = "Page cleared.")
        }
    }

    // ------------------------------------------------------------------ pipeline

    private fun runPipeline(file: File, cachedAnalysisJson: String?) {
        job?.cancel()
        resetScene()
        settings.drawingInProgress = true
        _state.update {
            DrawingUiState(stage = Stage.IMAGE_LOADING, pageVisible = wantPage(it.pageVisible))
        }
        job = scope.launch {
            try {
                val profile = QualityProfile.forLevel(settings.current.quality)

                // Stage 1 — image loading
                val loaded = images.load(file)
                val gray = withContext(Dispatchers.Default) {
                    try {
                        images.toGray(loaded.flat, profile.workSize)
                    } finally {
                        loaded.flat.recycle()
                    }
                }

                // Stage 2 — AI analysis (falls back to local analysis with a clear message)
                setStage(Stage.AI_ANALYSIS)
                val outcome = if (cachedAnalysisJson != null) {
                    analysis.parse(cachedAnalysisJson)
                } else {
                    analysis.analyze(keys.getKey(), settings.current.model, loaded.jpeg)
                }
                var ai: AiAnalysis? = null
                when (outcome) {
                    is AnalysisOutcome.Ai -> {
                        ai = outcome.analysis
                        images.saveAnalysisJson(outcome.rawJson)
                        val what = ai.subject.ifEmpty { "analysis ready" }
                        _state.update { it.copy(notice = "Gemini: $what", noticeIsWarning = false) }
                    }
                    is AnalysisOutcome.Fallback -> {
                        _state.update { it.copy(notice = outcome.reason, noticeIsWarning = true) }
                    }
                }

                // Stage 3 — image processing (edges, contours)
                setStage(Stage.IMAGE_PROCESSING)
                val regions = if (ai != null) RegionMap.fromAnalysis(ai) else RegionMap.centerPrior()
                val processed = withContext(Dispatchers.Default) {
                    ImageProcessingEngine(profile).process(gray, regions) { ensureActive() }
                }

                // Stage 4 — path organisation
                setStage(Stage.PATH_ORGANIZATION)
                val seed = file.length() xor file.lastModified()
                val newPlan = withContext(Dispatchers.Default) {
                    SketchPathGenerator(profile).generate(processed, ai, regions, seed) { ensureActive() }
                }

                // Stage 5 — animation starts
                val s = _state.value
                startAnimation(newPlan, s.notice, s.noticeIsWarning)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ImageLoadException) {
                fail(e.userMessage)
            } catch (e: SketchGenerationException) {
                fail(e.message ?: "The image could not be converted into a drawing.")
            } catch (e: OutOfMemoryError) {
                fail("Not enough memory to process this image. Try the Low quality setting or a smaller photo.")
            } catch (e: Exception) {
                fail("The drawing engine failed (${e.javaClass.simpleName}). Please try again.")
            }
        }
    }

    private fun resetScene() {
        plan = null
        engine = null
        cleanup.reset()
        for (c in canvases) {
            c.onSceneChanged(null)
            c.requestRedraw()
        }
    }

    private fun startAnimation(newPlan: SketchPlan, notice: String?, warning: Boolean) {
        plan = newPlan
        engine = DrawingAnimationEngine(newPlan, settings.current.speed)
        cleanup.reset()
        for (c in canvases) {
            c.onSceneChanged(newPlan)
            c.onCleanupLevel(0f)
            c.requestRedraw()
        }
        settings.drawingInProgress = true
        _state.value = DrawingUiState(
            stage = Stage.SKETCH_ANIMATION,
            notice = notice,
            noticeIsWarning = warning,
            hasScene = true,
            canRestart = true,
            pageVisible = wantPage(_state.value.pageVisible),
        )
        loopActive = false
        ensureFrames()
    }

    private fun setStage(stage: Stage) {
        _state.update { it.copy(stage = stage) }
    }

    private fun fail(message: String) {
        settings.drawingInProgress = false
        _state.update {
            DrawingUiState(
                stage = Stage.ERROR,
                error = message,
                pageVisible = it.pageVisible,
                notice = it.notice,
                noticeIsWarning = it.noticeIsWarning,
            )
        }
    }

    // ------------------------------------------------------------------ animation clock

    private val frameCallback = Choreographer.FrameCallback { nanos ->
        frameScheduled = false
        onFrame(nanos)
    }

    private fun shouldRun(): Boolean {
        val e = engine ?: return false
        if (canvases.isEmpty()) return false
        val running = !_state.value.paused && !e.finished
        return running || cleanup.isAnimating(e.progress, e.finished)
    }

    private fun ensureFrames() {
        if (frameScheduled) return
        if (!shouldRun()) {
            loopActive = false
            return
        }
        if (!loopActive) {
            loopActive = true
            lastFrameNanos = 0L
        }
        frameScheduled = true
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun onFrame(nanos: Long) {
        val e = engine ?: return
        val dt = if (lastFrameNanos == 0L) 16.7f else ((nanos - lastFrameNanos) / 1_000_000f).coerceIn(0f, 100f)
        lastFrameNanos = nanos

        if (!_state.value.paused && !e.finished) e.advance(dt, mux)

        val before = cleanup.level
        val level = cleanup.update(dt, e.progress, e.finished)
        if (level != before) for (c in canvases) c.onCleanupLevel(level)

        publish(e)
        for (c in canvases) c.requestRedraw()
        ensureFrames()
    }

    private fun publish(e: DrawingAnimationEngine) {
        val fading = cleanup.isAnimating(e.progress, e.finished)
        val stage = when {
            e.finished && !fading -> Stage.COMPLETED
            fading || (!e.finished && cleanup.level > 0.001f) -> Stage.CLEANUP
            else -> Stage.SKETCH_ANIMATION
        }
        val cur = _state.value
        val progress = e.progress
        if (stage != cur.stage || kotlin.math.abs(progress - cur.progress) >= 0.004f) {
            _state.update { it.copy(stage = stage, progress = progress) }
            if (stage == Stage.COMPLETED) settings.drawingInProgress = false
        }
    }
}
