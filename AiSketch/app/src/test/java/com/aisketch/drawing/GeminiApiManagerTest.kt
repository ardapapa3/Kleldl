package com.aisketch.drawing

import com.aisketch.drawing.ai.AnalysisOutcome
import com.aisketch.drawing.ai.AnalysisPrompt
import com.aisketch.drawing.ai.GeminiApiManager
import com.aisketch.drawing.ai.GeminiErrorKind
import com.aisketch.drawing.ai.GeminiResult
import com.aisketch.drawing.ai.ImageAnalysisManager
import com.aisketch.drawing.ai.KeyValidation
import com.aisketch.drawing.ai.MiniJson
import com.aisketch.drawing.ai.ModelSelector
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Exercises the real HTTP code path against a local fake of the Gemini REST API. */
class GeminiApiManagerTest {

    private class Req(val method: String, val path: String, val query: String?, val key: String?, val body: String)

    private lateinit var server: MiniServer
    private val seen = CopyOnWriteArrayList<Req>()
    @Volatile private var handler: (Req) -> Pair<Int, String> = { Pair(404, "{}") }

    private fun api(online: Boolean = true) =
        GeminiApiManager({ online }, "http://127.0.0.1:${server.port}/v1beta", 3000, 5000, listOf(1L, 1L))

    @Before
    fun start() {
        server = MiniServer { method, path, query, key, body ->
            val req = Req(method, path, query, key, body)
            seen.add(req)
            handler(req)
        }
    }

    @After
    fun stop() = server.stop()

    private fun ok(text: String) = Pair(200, """{"candidates":[{"content":{"parts":[{"text":${MiniJson.stringify(text)}}]},"finishReason":"STOP"}]}""")

    private val modelsJson = """{"models":[
        {"name":"models/gemini-2.5-flash","supportedGenerationMethods":["generateContent"]},
        {"name":"models/gemini-3.8-flash","supportedGenerationMethods":["generateContent","countTokens"]},
        {"name":"models/text-embedding-9","supportedGenerationMethods":["embedContent"]}]}"""

    private val invalidKey = Pair(400, """{"error":{"code":400,"message":"API key not valid. Please pass a valid API key.","status":"INVALID_ARGUMENT","details":[{"@type":"type.googleapis.com/google.rpc.ErrorInfo","reason":"API_KEY_INVALID"}]}}""")

    @Test
    fun validKeyIsAcceptedAndBestModelChosen() = runBlocking {
        handler = { r -> if (r.method == "GET") Pair(200, modelsJson) else ok("OK") }
        val v = api().validateKey("KEY-123")
        assertTrue(v is KeyValidation.Valid)
        assertEquals("gemini-3.8-flash", (v as KeyValidation.Valid).model)
        // key travels in the header only, never in the URL
        assertTrue(seen.all { it.key == "KEY-123" && it.query?.contains("KEY-123") != true && !it.path.contains("KEY-123") })
        assertTrue(seen.any { it.method == "POST" && it.path.endsWith("gemini-3.8-flash:generateContent") })
    }

    @Test
    fun invalidKeyIsReported() = runBlocking {
        handler = { invalidKey }
        val v = api().validateKey("bad")
        assertEquals(GeminiErrorKind.INVALID_KEY, (v as KeyValidation.Invalid).error.kind)
    }

    @Test
    fun expiredRestrictedLeakedQuotaAreDistinguished() = runBlocking {
        val cases = listOf(
            Pair(400, """{"error":{"code":400,"message":"API key expired. Please renew the API key.","status":"INVALID_ARGUMENT"}}""") to GeminiErrorKind.EXPIRED_KEY,
            Pair(403, """{"error":{"code":403,"message":"Your API key was reported as leaked.","status":"PERMISSION_DENIED"}}""") to GeminiErrorKind.KEY_BLOCKED,
            Pair(403, """{"error":{"code":403,"message":"Requests from this referrer are blocked.","status":"PERMISSION_DENIED"}}""") to GeminiErrorKind.KEY_RESTRICTED,
            Pair(429, """{"error":{"code":429,"message":"quota","status":"RESOURCE_EXHAUSTED"}}""") to GeminiErrorKind.QUOTA_EXCEEDED,
            Pair(404, "not json") to GeminiErrorKind.MODEL_NOT_FOUND,
        )
        for ((resp, kind) in cases) {
            handler = { resp }
            val r = api().listModels("k")
            assertEquals("for $kind", kind, (r as GeminiResult.Err).error.kind)
        }
    }

    @Test
    fun quotaExceededDuringPingStillMeansValidKey() = runBlocking {
        handler = { r -> if (r.method == "GET") Pair(200, modelsJson) else Pair(429, """{"error":{"code":429,"message":"x","status":"RESOURCE_EXHAUSTED"}}""") }
        val v = api().validateKey("k") as KeyValidation.Valid
        assertNotNull(v.warning)
    }

    @Test
    fun offlineAndUnreachableAreReported() = runBlocking {
        val off = api(online = false).listModels("k") as GeminiResult.Err
        assertEquals(GeminiErrorKind.NO_NETWORK, off.error.kind)
        server.stop()
        val dead = api().listModels("k") as GeminiResult.Err
        assertEquals(GeminiErrorKind.NO_NETWORK, dead.error.kind)
        server = MiniServer { _, _, _, _, _ -> Pair(404, "{}") } // so @After works
    }

    @Test
    fun serverErrorsAreRetriedThenSucceed() = runBlocking {
        var posts = 0
        handler = { r -> if (r.method == "POST" && ++posts < 3) Pair(503, """{"error":{"code":503,"message":"busy","status":"UNAVAILABLE"}}""") else ok("fine") }
        val r = api().generateText("k", "gemini-3.8-flash", "hi")
        assertEquals("fine", (r as GeminiResult.Ok).value)
        assertEquals(3, posts)
    }

    @Test
    fun analysisFallsBackThroughRequestLayouts() = runBlocking {
        val analysisJson = """{"subject":"cat","complexity":"low","background_detail":"low","regions":[{"label":"cat","importance":5,"detail_level":"high","box_2d":[100,100,900,900],"draw_order":1}]}"""
        // The server only understands the legacy layout and rejects the first with 400.
        handler = { r ->
            if (r.body.contains("responseFormat")) Pair(400, """{"error":{"code":400,"message":"Unknown name responseFormat","status":"INVALID_ARGUMENT"}}""")
            else ok(analysisJson)
        }
        val out = ImageAnalysisManager(api()).analyze("k", "gemini-3.8-flash", ByteArray(64) { it.toByte() })
        assertTrue(out is AnalysisOutcome.Ai)
        assertEquals("cat", (out as AnalysisOutcome.Ai).analysis.subject)
        val posts = seen.filter { it.method == "POST" }
        assertEquals(2, posts.size)
        assertTrue(posts[0].body.contains("\"responseFormat\""))
        assertTrue(posts[1].body.contains("\"responseMimeType\":\"application/json\"") && posts[1].body.contains("responseJsonSchema"))
        // request shape: image part first, as inline_data with base64
        val body = MiniJson.asMap(MiniJson.parse(posts[0].body))!!
        val parts = MiniJson.asList(MiniJson.asMap(MiniJson.asList(body["contents"])!![0])!!["parts"])!!
        assertNotNull(MiniJson.asMap(MiniJson.asMap(parts[0])!!["inline_data"])!!["data"])
        assertTrue((MiniJson.asString(MiniJson.asMap(parts[1])!!["text"]) ?: "").contains("pencil-sketch"))
    }

    @Test
    fun analysisProblemsBecomeClearFallbacks() = runBlocking {
        handler = { invalidKey }
        var out = ImageAnalysisManager(api()).analyze("k", null, ByteArray(8))
        assertTrue(out is AnalysisOutcome.Fallback && out.reason.contains("not valid") && out.reason.contains("local edge detection"))

        handler = { ok("I'm sorry, I can't help with that.") }
        out = ImageAnalysisManager(api()).analyze("k", null, ByteArray(8))
        assertTrue(out is AnalysisOutcome.Fallback && out.reason.contains("unusable"))

        handler = { Pair(200, """{"promptFeedback":{"blockReason":"SAFETY"}}""") }
        out = ImageAnalysisManager(api()).analyze("k", null, ByteArray(8))
        assertTrue(out is AnalysisOutcome.Fallback && out.error?.kind == GeminiErrorKind.BLOCKED_CONTENT)

        out = ImageAnalysisManager(api()).analyze("   ", null, ByteArray(8))
        assertTrue(out is AnalysisOutcome.Fallback && out.error == null)
    }

    @Test
    fun thoughtPartsAreIgnored() = runBlocking {
        handler = { Pair(200, """{"candidates":[{"content":{"parts":[{"thought":true,"text":"thinking..."},{"text":"{\"a\":1}"}]}}]}""") }
        val r = api().generateText("k", "m", "x") as GeminiResult.Ok
        assertEquals("""{"a":1}""", r.value)
    }

    @Test
    fun modelSelection() {
        assertEquals("gemini-3.8-flash", ModelSelector.choose(listOf("gemini-2.5-flash", "gemini-3.8-flash")))
        assertEquals("gemini-9.1-flash", ModelSelector.choose(listOf("gemini-9.0-flash", "gemini-9.1-flash", "gemini-9.1-flash-lite", "gemini-9.1-pro")))
        assertNull(ModelSelector.choose(listOf("gemini-9.1-pro", "embedding-1")))
    }

    @Test
    fun schemaIsSerializable() {
        val s = MiniJson.stringify(AnalysisPrompt.schema())
        assertTrue(s.contains("box_2d") && s.contains("\"required\""))
        assertFalse(s.contains("null"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun plainHttpToRemoteHostIsRefused() {
        GeminiApiManager({ true }, "http://example.com/v1beta")
    }
}

/**
 * Tiny HTTP/1.1 server on a loopback socket. (com.sun.net.httpserver is not on the Android unit-test
 * classpath, so a plain ServerSocket is used.) Starts listening as soon as it is constructed.
 */
private class MiniServer(private val onRequest: (String, String, String?, String?, String) -> Pair<Int, String>) {
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = socket.localPort

    init {
        Thread {
            while (!socket.isClosed) {
                val c = try {
                    socket.accept()
                } catch (e: Exception) {
                    break
                }
                Thread { serve(c) }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
    }

    fun stop() {
        try {
            socket.close()
        } catch (e: Exception) {
        }
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
            if (b == '\n'.code) return buf.toString("ISO-8859-1").trimEnd('\r')
            buf.write(b)
        }
    }

    private fun serve(c: Socket) {
        c.use {
            val input = c.getInputStream()
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            val target = parts.getOrElse(1) { "/" }
            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val i = line.indexOf(':')
                if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
            }
            val len = headers["content-length"]?.toIntOrNull() ?: 0
            val body = ByteArray(len)
            var read = 0
            while (read < len) {
                val n = input.read(body, read, len - read)
                if (n < 0) break
                read += n
            }
            val path = target.substringBefore('?')
            val query = if (target.contains('?')) target.substringAfter('?') else null
            val (code, text) = onRequest(parts[0], path, query, headers["x-goog-api-key"], String(body, 0, read, Charsets.UTF_8))
            val bytes = text.toByteArray(Charsets.UTF_8)
            val out = c.getOutputStream()
            out.write(
                ("HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
                    .toByteArray(Charsets.ISO_8859_1),
            )
            out.write(bytes)
            out.flush()
        }
    }
}
