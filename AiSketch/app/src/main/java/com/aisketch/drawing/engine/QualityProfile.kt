package com.aisketch.drawing.engine

enum class QualityLevel { LOW, MEDIUM, HIGH }

enum class DrawingSpeed(
    /** Target wall-clock duration for a typical drawing. */
    val targetSeconds: Float,
    /** Allowed pencil speed range in image-diagonals per second. */
    val minDiagPerSec: Float,
    val maxDiagPerSec: Float,
) {
    SLOW(120f, 0.25f, 3.0f),
    MEDIUM(60f, 0.45f, 4.5f),
    FAST(25f, 0.9f, 10f),
}

/** All tunables that depend on the "Drawing Quality" setting. */
class QualityProfile(
    val level: QualityLevel,
    /** Longest side of the working image in pixels. */
    val workSize: Int,
    val blurSigma: Float,
    /** Gradient-magnitude percentile used as the Canny high threshold. */
    val edgePercentile: Float,
    val lowRatio: Float,
    /** Edge chains shorter than this many pixels are dropped before smoothing. */
    val minChainPx: Int,
    val simplifyEps: Float,
    val resampleStep: Float,
    /** Minimum final stroke length (px) in an average-detail region. */
    val minStrokeLen: Float,
    val hatchSpacing: Float,
    val hatchLevels: Int,
    val maxHatchStrokes: Int,
    val maxEdgeStrokes: Int,
    val constructionCount: Int,
) {
    companion object {
        fun forLevel(level: QualityLevel): QualityProfile = when (level) {
            QualityLevel.LOW -> QualityProfile(
                level, 512, 1.2f, 0.955f, 0.42f, 8, 1.1f, 3.0f, 14f, 5.5f, 2, 900, 450, 8,
            )
            QualityLevel.MEDIUM -> QualityProfile(
                level, 768, 1.3f, 0.935f, 0.40f, 7, 0.9f, 2.6f, 10f, 5.2f, 3, 2200, 1100, 14,
            )
            QualityLevel.HIGH -> QualityProfile(
                level, 1024, 1.5f, 0.915f, 0.38f, 6, 0.7f, 2.4f, 7f, 4.2f, 4, 4500, 2500, 22,
            )
        }
    }
}
