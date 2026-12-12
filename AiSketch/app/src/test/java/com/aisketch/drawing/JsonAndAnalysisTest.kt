package com.aisketch.drawing

import com.aisketch.drawing.ai.AnalysisFormatException
import com.aisketch.drawing.ai.AnalysisParser
import com.aisketch.drawing.ai.DetailLevel
import com.aisketch.drawing.ai.JsonException
import com.aisketch.drawing.ai.MiniJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class JsonAndAnalysisTest {

    @Test
    fun parsesNestedJson() {
        val v = MiniJson.asMap(MiniJson.parse("""{"a":[1,2.5,{"b":"x\né"}],"t":true,"n":null}"""))!!
        assertEquals(3, MiniJson.asList(v["a"])!!.size)
        assertEquals(true, v["t"])
        assertNull(v["n"])
        assertEquals("x\né", MiniJson.asString(MiniJson.asMap(MiniJson.asList(v["a"])!![2])!!["b"]))
    }

    @Test
    fun roundTripsThroughStringify() {
        val src = mapOf("k" to listOf(1, 2.5, "q\"uote", null, true), "m" to mapOf("z" to 0))
        val back = MiniJson.parse(MiniJson.stringify(src))
        assertEquals(MiniJson.stringify(src), MiniJson.stringify(back))
    }

    @Test
    fun rejectsMalformedJson() {
        for (bad in listOf("{", "[1,2", """{"a":}""", "{'a':1}", "tru", """{"a":1} x""", "\"abc")) {
            try {
                MiniJson.parse(bad)
                fail("accepted: $bad")
            } catch (e: JsonException) {
                // expected
            }
        }
    }

    @Test
    fun deeplyNestedJsonIsRejectedNotCrashed() {
        val deep = "[".repeat(5000) + "]".repeat(5000)
        try {
            MiniJson.parse(deep)
            fail("accepted")
        } catch (e: JsonException) {
            // expected, no StackOverflowError
        }
    }

    private val good = """
        Here you go:
        ```json
        {"subject":"a red barn","complexity":"high","composition_notes":"centered","background_detail":"low",
         "regions":[
          {"label":"barn","importance":5,"detail_level":"high","box_2d":[200,100,900,800],
           "outline":[[210,110],[300,500],[890,790],[880,120]],"draw_order":2},
          {"label":"sky","importance":1,"detail_level":"low","box_2d":[0,0,300,1000],"draw_order":1}
         ]}
        ```
    """.trimIndent()

    @Test
    fun parsesFencedGeminiOutputAndConvertsBoxes() {
        val a = AnalysisParser.parse(good)
        assertEquals("a red barn", a.subject)
        assertEquals(DetailLevel.LOW, a.background)
        assertEquals(2, a.regions.size)
        // sorted by draw_order: sky first
        assertEquals("sky", a.regions[0].label)
        val barn = a.regions[1]
        assertEquals(0.1f, barn.x0, 1e-4f)   // xmin = 100/1000
        assertEquals(0.2f, barn.y0, 1e-4f)   // ymin = 200/1000
        assertEquals(0.8f, barn.x1, 1e-4f)
        assertEquals(0.9f, barn.y1, 1e-4f)
        assertEquals(4, barn.outline.size)
        assertEquals(0.5f, barn.outline[1].x, 1e-4f) // [y,x] = [300,500]
        assertEquals(0.3f, barn.outline[1].y, 1e-4f)
    }

    @Test
    fun acceptsFractionBoxesAndClampsValues() {
        val a = AnalysisParser.parse("""{"subject":"s","regions":[{"label":"r","importance":99,"box_2d":[0.1,0.2,0.6,0.7],"draw_order":1}]}""")
        val r = a.regions.single()
        assertEquals(5, r.importance)
        assertEquals(0.2f, r.x0, 1e-4f)
        assertEquals(0.7f, r.x1, 1e-4f)
        val b = AnalysisParser.parse("""{"subject":"s","regions":[{"label":"r","box_2d":[-50,-10,5000,2000]}]}""")
        assertTrue(b.regions.single().x1 <= 1f && b.regions.single().x0 >= 0f)
    }

    @Test
    fun dropsInvalidRegionsAndCapsCounts() {
        val regions = (1..60).joinToString(",") { """{"label":"r$it","box_2d":[0,0,500,500],"draw_order":$it}""" }
        val bad = """{"label":"bad","box_2d":[1,2,3]},{"label":"tiny","box_2d":[10,10,11,11]},"str",null"""
        val a = AnalysisParser.parse("""{"subject":"x","regions":[$bad,$regions]}""")
        assertEquals(AnalysisParser.MAX_REGIONS, a.regions.size)
        assertTrue(a.regions.none { it.label == "bad" || it.label == "tiny" })
    }

    @Test
    fun rejectsUnusableOutput() {
        for (bad in listOf("no json at all", "{}", """{"regions":"nope"}""", "[1,2,3]", """{"subject":""" )) {
            try {
                AnalysisParser.parse(bad)
                fail("accepted: $bad")
            } catch (e: AnalysisFormatException) {
                // expected
            }
        }
    }

    @Test
    fun stripsControlCharactersFromLabels() {
        val a = AnalysisParser.parse("""{"subject":"line1\nline2\u0007","regions":[]}""")
        assertTrue(a.subject.none { it.isISOControl() })
    }
}
