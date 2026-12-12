package com.aisketch.drawing.engine

import kotlin.math.max
import kotlin.math.min

/**
 * "Automatic Sketch Cleanup": gradually erases the temporary (guide + construction) layer as the
 * drawing nears completion, without touching the final layer.
 *
 * The erase level (0 = untouched .. 1 = gone) follows a target that depends on drawing progress,
 * but never moves faster than [RATE_PER_SEC], so switching the setting on or off at any moment,
 * or finishing the drawing, always fades smoothly instead of snapping. Individual strokes fade out
 * at staggered times so it looks like the pencil construction lines are being rubbed away.
 */
class SketchCleanupEngine(enabled: Boolean) {

    var enabled: Boolean = enabled

    /** Current erase level 0..1. */
    var level: Float = 0f
        private set

    /** Where [level] is heading given the drawing state. */
    fun target(drawProgress: Float, finished: Boolean): Float {
        if (!enabled) return 0f
        if (finished) return 1f
        val p = Geo.smoothstep((drawProgress - START) / (1f - START))
        return p * BEFORE_FINISH
    }

    /** True while [level] still has to move, i.e. frames must keep being drawn. */
    fun isAnimating(drawProgress: Float, finished: Boolean): Boolean =
        Math.abs(target(drawProgress, finished) - level) > 0.0005f

    /** @return the new level. */
    fun update(dtMs: Float, drawProgress: Float, finished: Boolean): Float {
        val t = target(drawProgress, finished)
        val step = RATE_PER_SEC * min(max(dtMs, 0f), 100f) / 1000f
        level = if (t > level) min(t, level + step) else max(t, level - step * 3f)
        return level
    }

    fun reset() {
        level = 0f
    }

    /** Opacity 0..1 of one temporary stroke at the current [level]. */
    fun strokeAlpha(seed: Int): Float = strokeAlpha(level, seed)

    companion object {
        /** Cleanup begins once this share of the drawing is done. */
        const val START = 0.78f

        /** Erase level reached by the time the last stroke is drawn; the rest happens afterwards. */
        const val BEFORE_FINISH = 0.7f

        const val RATE_PER_SEC = 0.22f

        fun strokeAlpha(level: Float, seed: Int): Float {
            val offset = Geo.hash01(seed, 7) * 0.5f
            val local = Geo.clamp((level - offset) / 0.5f, 0f, 1f)
            return 1f - Geo.smoothstep(local)
        }
    }
}
