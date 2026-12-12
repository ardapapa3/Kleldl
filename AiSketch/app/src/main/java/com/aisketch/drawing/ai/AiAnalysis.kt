package com.aisketch.drawing.ai

enum class DetailLevel { NONE, LOW, MEDIUM, HIGH }

enum class Complexity { LOW, MEDIUM, HIGH }

class AiPoint(val x: Float, val y: Float)

/** One object/region found by Gemini. All coordinates are normalized 0..1, origin top-left. */
class AiRegion(
    val label: String,
    val importance: Int,
    val detail: DetailLevel,
    val x0: Float,
    val y0: Float,
    val x1: Float,
    val y1: Float,
    val outline: List<AiPoint>,
    val order: Int,
) {
    val area: Float get() = (x1 - x0) * (y1 - y0)
}

/** Validated structural analysis of a photograph. */
class AiAnalysis(
    val subject: String,
    val complexity: Complexity,
    val notes: String,
    val background: DetailLevel,
    val regions: List<AiRegion>,
)

class AnalysisFormatException(message: String) : Exception(message)

/**
 * Turns Gemini's text output into a validated [AiAnalysis]. Everything the model returns is
 * treated as untrusted: numbers are clamped, counts are capped, strings are length-limited and
 * stripped of control characters. Anything unusable raises [AnalysisFormatException] so the
 * caller can fall back to local analysis.
 */
object AnalysisParser {
    const val MAX_REGIONS = 24
    const val MAX_OUTLINE_POINTS = 40
    private const val MIN_BOX = 0.02f

    fun parse(modelText: String): AiAnalysis {
        val json = extractJsonObject(modelText)
        val root = try {
            MiniJson.asMap(MiniJson.parse(json))
        } catch (e: JsonException) {
            throw AnalysisFormatException("Gemini returned malformed JSON: ${e.message}")
        } ?: throw AnalysisFormatException("Gemini JSON root is not an object")

        val regionsRaw = MiniJson.asList(root["regions"]) ?: emptyList()
        val regions = ArrayList<AiRegion>()
        for ((index, raw) in regionsRaw.withIndex()) {
            if (regions.size >= MAX_REGIONS) break
            val region = parseRegion(MiniJson.asMap(raw), index) ?: continue
            regions.add(region)
        }
        val subject = cleanText(MiniJson.asString(root["subject"]), 100)
        if (regions.isEmpty() && subject.isEmpty()) {
            throw AnalysisFormatException("Gemini JSON contained no usable regions or subject")
        }
        return AiAnalysis(
            subject = subject,
            complexity = parseComplexity(MiniJson.asString(root["complexity"])),
            notes = cleanText(MiniJson.asString(root["composition_notes"]), 200),
            background = parseDetail(MiniJson.asString(root["background_detail"]), DetailLevel.MEDIUM),
            regions = regions.sortedBy { it.order },
        )
    }

    /** Strips Markdown fences / chatter and returns the outermost {...} block. */
    fun extractJsonObject(text: String): String {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) throw AnalysisFormatException("Gemini response contained no JSON object")
        return text.substring(start, end + 1)
    }

    private fun parseRegion(map: Map<String, Any?>?, index: Int): AiRegion? {
        if (map == null) return null
        val box = MiniJson.asList(map["box_2d"]) ?: return null
        if (box.size != 4) return null
        val nums = box.map { MiniJson.asDouble(it) ?: return null }
        val scale = scaleFor(nums.maxOrNull() ?: return null)
        val ymin = clamp01((nums[0] / scale).toFloat())
        val xmin = clamp01((nums[1] / scale).toFloat())
        val ymax = clamp01((nums[2] / scale).toFloat())
        val xmax = clamp01((nums[3] / scale).toFloat())
        val x0 = minOf(xmin, xmax)
        val x1 = maxOf(xmin, xmax)
        val y0 = minOf(ymin, ymax)
        val y1 = maxOf(ymin, ymax)
        if (x1 - x0 < MIN_BOX || y1 - y0 < MIN_BOX) return null

        val outline = ArrayList<AiPoint>()
        val rawOutline = MiniJson.asList(map["outline"])
        if (rawOutline != null) {
            for (pt in rawOutline) {
                if (outline.size >= MAX_OUTLINE_POINTS) break
                val pair = MiniJson.asList(pt) ?: continue
                if (pair.size != 2) continue
                val y = MiniJson.asDouble(pair[0]) ?: continue
                val x = MiniJson.asDouble(pair[1]) ?: continue
                outline.add(AiPoint(clamp01((x / scale).toFloat()), clamp01((y / scale).toFloat())))
            }
        }
        val importance = (MiniJson.asDouble(map["importance"]) ?: 3.0).let { Math.round(it).toInt() }.coerceIn(1, 5)
        val order = (MiniJson.asDouble(map["draw_order"]) ?: (index + 1).toDouble()).let { Math.round(it).toInt() }
        return AiRegion(
            label = cleanText(MiniJson.asString(map["label"]), 60).ifEmpty { "region ${index + 1}" },
            importance = importance,
            detail = parseDetail(MiniJson.asString(map["detail_level"]), DetailLevel.MEDIUM),
            x0 = x0, y0 = y0, x1 = x1, y1 = y1,
            outline = if (outline.size >= 3) outline else emptyList(),
            order = order,
        )
    }

    /** Gemini documents 0-1000 boxes; tolerate a model that answers with 0-1 fractions instead. */
    private fun scaleFor(maxValue: Double): Double = if (maxValue <= 1.0001) 1.0 else 1000.0

    private fun parseComplexity(s: String?): Complexity = when (s?.trim()?.lowercase()) {
        "low" -> Complexity.LOW
        "high" -> Complexity.HIGH
        else -> Complexity.MEDIUM
    }

    private fun parseDetail(s: String?, default: DetailLevel): DetailLevel = when (s?.trim()?.lowercase()) {
        "none" -> DetailLevel.NONE
        "low" -> DetailLevel.LOW
        "medium" -> DetailLevel.MEDIUM
        "high" -> DetailLevel.HIGH
        else -> default
    }

    private fun clamp01(v: Float): Float = if (v < 0f) 0f else if (v > 1f) 1f else v

    internal fun cleanText(s: String?, max: Int): String {
        if (s == null) return ""
        val sb = StringBuilder()
        for (c in s) {
            if (c.isISOControl()) sb.append(' ') else sb.append(c)
            if (sb.length >= max) break
        }
        return sb.toString().trim()
    }
}
