package com.aisketch.drawing.draw

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.view.View
import com.aisketch.drawing.engine.Geo
import com.aisketch.drawing.engine.Layer
import com.aisketch.drawing.engine.SketchCleanupEngine
import com.aisketch.drawing.engine.SketchPlan
import com.aisketch.drawing.engine.Stroke
import com.aisketch.drawing.engine.StrokeKind
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * The white drawing page. It does no animation of its own: [DrawingController] feeds it pencil
 * segments, and it paints them into two separate transparent bitmaps:
 *
 *  - [tempBitmap]  guides + construction lines (what Automatic Sketch Cleanup erases)
 *  - [finalBitmap] outlines, details and shading (never touched by cleanup)
 *
 * Because the layers are separate, fading the temporary layer can never damage the final drawing.
 * Strokes are painted with DARKEN blending in opaque grey, like graphite: overlapping lines never
 * get lighter and joins between segments never show dots.
 */
class DrawingCanvasView(context: Context, private val controller: DrawingController) : View(context), CanvasTarget {

    private var plan: SketchPlan? = null
    private var finalBitmap: Bitmap? = null
    private var tempBitmap: Bitmap? = null
    private var finalCanvas: Canvas? = null
    private var tempCanvas: Canvas? = null

    private var scale = 1f
    private var offX = 0f
    private var offY = 0f
    private var unit = 1f
    private var cleanupLevel = 0f

    private var penX = 0f
    private var penY = 0f
    private var penVisible = false

    private val density = resources.displayMetrics.density

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DARKEN)
    }
    private val pencilBody = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
        color = 0xFFF2C94C.toInt()
    }
    private val pencilTip = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
        color = 0xFFF4D7B0.toInt()
    }
    private val pencilLead = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = 0xFF2B2B2E.toInt()
    }
    private val path = Path()

    init {
        setBackgroundColor(Color.WHITE)
        setLayerType(LAYER_TYPE_NONE, null)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        controller.attachCanvas(this)
    }

    override fun onDetachedFromWindow() {
        controller.detachCanvas(this)
        releaseBitmaps()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        releaseBitmaps()
        if (w <= 0 || h <= 0) return
        try {
            val bw = min(w, MAX_BITMAP)
            val bh = min(h, MAX_BITMAP)
            finalBitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            tempBitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            finalCanvas = Canvas(finalBitmap!!)
            tempCanvas = Canvas(tempBitmap!!)
        } catch (e: OutOfMemoryError) {
            releaseBitmaps()
            return
        }
        computeTransform()
        // The controller re-emits everything drawn so far into the fresh bitmaps.
        if (isAttachedToWindow) controller.resyncCanvas(this)
    }

    private fun releaseBitmaps() {
        finalCanvas = null
        tempCanvas = null
        finalBitmap?.recycle()
        tempBitmap?.recycle()
        finalBitmap = null
        tempBitmap = null
    }

    private fun computeTransform() {
        val p = plan
        if (p == null || width <= 0 || height <= 0) return
        val margin = 0.04f
        val availW = width * (1f - 2 * margin)
        val availH = height * (1f - 2 * margin)
        scale = min(availW / p.width, availH / p.height)
        offX = (width - p.width * scale) / 2f
        offY = (height - p.height * scale) / 2f
        unit = hypot(p.width * scale, p.height * scale) / 1000f
    }

    // ---------------------------------------------------------------- CanvasTarget

    override fun onSceneChanged(plan: SketchPlan?) {
        this.plan = plan
        finalBitmap?.eraseColor(Color.TRANSPARENT)
        tempBitmap?.eraseColor(Color.TRANSPARENT)
        cleanupLevel = 0f
        penVisible = false
        computeTransform()
        invalidate()
    }

    override fun onCleanupLevel(level: Float) {
        val changed = level != cleanupLevel
        cleanupLevel = level
        if (changed) redrawTempLayer()
    }

    override fun requestRedraw() {
        postInvalidateOnAnimation()
    }

    override fun segment(kind: Int, x0: Float, y0: Float, x1: Float, y1: Float, pressure: Float) {
        val k = StrokeKind.fromCode(kind)
        val c = (if (k.layer == Layer.TEMP) tempCanvas else finalCanvas) ?: return
        linePaint.color = grayColor(k, pressure)
        linePaint.strokeWidth = widthFor(k, pressure)
        c.drawLine(offX + x0 * scale, offY + y0 * scale, offX + x1 * scale, offY + y1 * scale, linePaint)
    }

    override fun penAt(x: Float, y: Float, down: Boolean) {
        penX = offX + x * scale
        penY = offY + y * scale
        penVisible = true
    }

    // ---------------------------------------------------------------- painting helpers

    private fun grayColor(kind: StrokeKind, pressure: Float): Int {
        val g = when (kind) {
            StrokeKind.OUTLINE, StrokeKind.DETAIL -> Geo.lerp(170f, 24f, pressure)
            StrokeKind.SHADE -> Geo.lerp(195f, 70f, pressure)
            StrokeKind.GUIDE, StrokeKind.CONSTRUCTION -> Geo.lerp(222f, 150f, pressure)
        }.toInt()
        return Color.rgb(g, g, g)
    }

    private fun widthFor(kind: StrokeKind, pressure: Float): Float {
        val base = when (kind) {
            StrokeKind.OUTLINE -> 1.6f
            StrokeKind.DETAIL -> 1.3f
            StrokeKind.SHADE -> 1.0f
            StrokeKind.GUIDE, StrokeKind.CONSTRUCTION -> 1.0f
        }
        return max(1f, unit * base * (0.7f + 0.3f * pressure))
    }

    /** Re-renders the temporary layer with each stroke at its own cleanup opacity. */
    private fun redrawTempLayer() {
        val c = tempCanvas ?: return
        val p = plan ?: return
        tempBitmap?.eraseColor(Color.TRANSPARENT)
        for (s in p.tempStrokes) {
            val a = SketchCleanupEngine.strokeAlpha(cleanupLevel, s.seed)
            if (a <= 0.01f) continue
            drawWholeStroke(c, s, a)
        }
    }

    private fun drawWholeStroke(c: Canvas, s: Stroke, alpha: Float) {
        if (s.pointCount < 2) return
        path.reset()
        path.moveTo(offX + s.xy[0] * scale, offY + s.xy[1] * scale)
        for (i in 1 until s.pointCount) {
            path.lineTo(offX + s.xy[i * 2] * scale, offY + s.xy[i * 2 + 1] * scale)
        }
        linePaint.color = grayColor(s.kind, s.darkness)
        linePaint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
        linePaint.strokeWidth = widthFor(s.kind, s.darkness)
        c.drawPath(path, linePaint)
        linePaint.alpha = 255
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.WHITE)
        tempBitmap?.let { canvas.drawBitmap(it, 0f, 0f, null) }
        finalBitmap?.let { canvas.drawBitmap(it, 0f, 0f, null) }
        if (penVisible && controller.state.value.isDrawing && !controller.state.value.paused) drawPencil(canvas)
    }

    /** A small pencil whose tip rests on the point being drawn. */
    private fun drawPencil(c: Canvas) {
        val u = density
        val w = 5f * u
        pencilBody.strokeWidth = w
        pencilTip.strokeWidth = w
        pencilLead.strokeWidth = 2.2f * u
        val tx = penX
        val ty = penY
        // pencil points up-right at 45 degrees
        c.drawLine(tx + 6f * u, ty - 6f * u, tx + 30f * u, ty - 30f * u, pencilBody)
        c.drawLine(tx + 1.2f * u, ty - 1.2f * u, tx + 6f * u, ty - 6f * u, pencilTip)
        c.drawPoint(tx, ty, pencilLead)
    }

    private companion object {
        const val MAX_BITMAP = 4096
    }
}
