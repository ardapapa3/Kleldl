package com.aisketch.drawing.ai

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.Base64
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

enum class GeminiErrorKind {
    NO_NETWORK,
    TIMEOUT,
    INVALID_KEY,
    EXPIRED_KEY,
    KEY_RESTRICTED,
    KEY_BLOCKED,
    QUOTA_EXCEEDED,
    MODEL_NOT_FOUND,
    BAD_REQUEST,
    SERVER,
    BLOCKED_CONTENT,
    EMPTY_RESPONSE,
    UNKNOWN,
}

class GeminiError(val kind: GeminiErrorKind, val detail: String, val httpCode: Int = 0) {
    /** Short message that is safe and understandable to show to the user. */
    val userMessage: String
        get() = when (kind) {
            GeminiErrorKind.NO_NETWORK -> "No internet connection (or Google could not be reached)."
            GeminiErrorKind.TIMEOUT -> "The Gemini request timed out."
            GeminiErrorKind.INVALID_KEY -> "The Gemini API key is not valid."
            GeminiErrorKind.EXPIRED_KEY -> "The Gemini API key has expired. Create a new key."
            GeminiErrorKind.KEY_RESTRICTED -> "This API key is not allowed to use the Gemini API (restricted key, disabled API, or billing/region limits)."
            GeminiErrorKind.KEY_BLOCKED -> "Google has blocked this API key (reported as leaked). Create a new key."
            GeminiErrorKind.QUOTA_EXCEEDED -> "Gemini quota or rate limit exceeded. Try again later."
            GeminiErrorKind.MODEL_NOT_FOUND -> "The selected Gemini model is not available for this key."
            GeminiErrorKind.BAD_REQUEST -> "Gemini rejected the request."
            GeminiErrorKind.SERVER -> "The Gemini service is temporarily unavailable."
            GeminiErrorKind.BLOCKED_CONTENT -> "Gemini declined to analyse this image."
            GeminiErrorKind.EMPTY_RESPONSE -> "Gemini returned an empty response."
            GeminiErrorKind.UNKNOWN -> "Unexpected Gemini error."
        }

    /** True when retrying with the same key can never help. */
    val isKeyProblem: Boolean
        get() = kind == GeminiErrorKind.INVALID_KEY || kind == GeminiErrorKind.EXPIRED_KEY ||
            kind == GeminiErrorKind.KEY_RESTRICTED || kind == GeminiErrorKind.KEY_BLOCKED
}

sealed class GeminiResult<out T> {
    class Ok<T>(val value: T) : GeminiResult<T>()
    class Err(val error: GeminiError) : GeminiResult<Nothing>()
}

sealed class KeyValidation {
    class Valid(val model: String, val warning: String?) : KeyValidation()
    class Invalid(val error: GeminiError) : KeyValidation()
}

/** Picks the best available Gemini model from a models.list response. */
object ModelSelector {
    /** Newest Flash models first (multimodal, fast, cheap). Falls back to any Flash model found. */
    val PREFERRED = listOf(
        "gemini-3.8-flash",
        "gemini-3.7-flash",
        "gemini-3.6-flash",
        "gemini-3.5-flash",
        "gemini-3.5-flash-lite",
        "gemini-3.1-flash-lite",
        "gemini-2.5-flash",
    )

    private val FLASH = Regex("^gemini-(\\d+)(?:\\.(\\d+))?-flash(-lite)?$")

    fun choose(available: List<String>, exclude: Set<String> = emptySet()): String? {
        val set = available.filter { it !in exclude }
        for (p in PREFERRED) if (p in set) return p
        return set.mapNotNull { name ->
            FLASH.matchEntire(name)?.let { m ->
                val major = m.groupValues[1].toInt()
                val minor = m.groupValues[2].toIntOrNull() ?: 0
                val lite = if (m.groupValues[3].isNotEmpty()) 0 else 1
                Triple(name, major * 1000 + minor, lite)
            }
        }.sortedWith(compareByDescending<Triple<String, Int, Int>> { it.second }.thenByDescending { it.third })
            .firstOrNull()?.first
    }
}

/**
 * Direct client for the Gemini Developer API (https://generativelanguage.googleapis.com/v1beta).
 *
 *  - models.list           GET  /models                       (also used to validate an API key)
 *  - models.generateContent POST /models/{model}:generateContent
 *
 * The key is sent in the `x-goog-api-key` header (never in the URL, so it can't end up in logs).
 * This class contains no android.* imports. [isOnline] lets the Android layer plug in a
 * ConnectivityManager check.
 */
class GeminiApiManager(
    private val isOnline: () -> Boolean = { true },
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 90_000,
    private val retryDelaysMs: List<Long> = listOf(1_500L, 3_500L),
) {
    init {
        require(baseUrl.startsWith("https://") || baseUrl.startsWith("http://127.0.0.1")) {
            "Gemini traffic must use HTTPS"
        }
    }

    private class Http(val code: Int, val body: String)

    // ------------------------------------------------------------------ public API

    /** Lists model ids (without the "models/" prefix) that support generateContent. */
    suspend fun listModels(key: String): GeminiResult<List<String>> {
        val names = ArrayList<String>()
        var token: String? = null
        for (page in 0 until 5) {
            val url = baseUrl + "/models?pageSize=100" + (token?.let { "&pageToken=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: "")
            val res = request("GET", url, key, null)
            val http = when (res) {
                is GeminiResult.Err -> return res
                is GeminiResult.Ok -> res.value
            }
            if (http.code !in 200..299) return GeminiResult.Err(mapHttpError(http.code, http.body))
            val root = try {
                MiniJson.asMap(MiniJson.parse(http.body))
            } catch (e: JsonException) {
                null
            } ?: return GeminiResult.Err(GeminiError(GeminiErrorKind.UNKNOWN, "Unreadable models list"))
            for (m in MiniJson.asList(root["models"]) ?: emptyList()) {
                val map = MiniJson.asMap(m) ?: continue
                val name = MiniJson.asString(map["name"]) ?: continue
                val methods = MiniJson.asList(map["supportedGenerationMethods"])?.mapNotNull { MiniJson.asString(it) }
                if (methods != null && "generateContent" !in methods) continue
                names.add(name.removePrefix("models/"))
            }
            token = MiniJson.asString(root["nextPageToken"])?.takeIf { it.isNotEmpty() }
            if (token == null) break
        }
        return GeminiResult.Ok(names)
    }

    /**
     * Full key check used by "Connect & Save" and "Test API Connection":
     * 1) models.list proves the key is genuine, 2) a tiny generateContent call proves the chosen
     * model really answers for this key (catches restricted keys and exhausted quota).
     */
    suspend fun validateKey(key: String, preferredModel: String? = null): KeyValidation {
        val listed = when (val r = listModels(key)) {
            is GeminiResult.Err -> return KeyValidation.Invalid(r.error)
            is GeminiResult.Ok -> r.value
        }
        val tried = HashSet<String>()
        var model = if (preferredModel != null && preferredModel in listed) preferredModel else ModelSelector.choose(listed)
        while (model != null) {
            tried.add(model)
            when (val ping = generateText(key, model, "Reply with the single word OK.")) {
                is GeminiResult.Ok -> return KeyValidation.Valid(model, null)
                is GeminiResult.Err -> {
                    val e = ping.error
                    when {
                        e.kind == GeminiErrorKind.QUOTA_EXCEEDED ->
                            return KeyValidation.Valid(model, "The key is valid, but its quota is currently exceeded.")
                        e.kind == GeminiErrorKind.SERVER || e.kind == GeminiErrorKind.TIMEOUT ->
                            return KeyValidation.Valid(model, "The key is valid, but Gemini did not answer the test request in time.")
                        e.kind == GeminiErrorKind.MODEL_NOT_FOUND || e.kind == GeminiErrorKind.BAD_REQUEST ->
                            model = ModelSelector.choose(listed, tried)
                        else -> return KeyValidation.Invalid(e)
                    }
                }
            }
        }
        return KeyValidation.Invalid(GeminiError(GeminiErrorKind.MODEL_NOT_FOUND, "No usable Gemini model for this key"))
    }

    /** Text-only call, used for the connection test. Returns the model's text. */
    suspend fun generateText(key: String, model: String, prompt: String): GeminiResult<String> {
        val body = MiniJson.stringify(
            mapOf("contents" to listOf(mapOf("parts" to listOf(mapOf("text" to prompt))))),
        )
        return generate(key, model, body)
    }

    /**
     * Sends the photograph with the analysis prompt and returns Gemini's raw JSON text.
     * Tries the currently documented REST field layout first and falls back to older layouts if the
     * server answers 400 INVALID_ARGUMENT, so a schema-field change on Google's side degrades
     * gracefully instead of breaking analysis.
     */
    suspend fun analyzeImage(key: String, model: String, jpeg: ByteArray, prompt: String, schema: Map<String, Any?>): GeminiResult<String> {
        val b64 = Base64.getEncoder().encodeToString(jpeg)
        val parts = listOf(
            mapOf("inline_data" to mapOf("mime_type" to "image/jpeg", "data" to b64)),
            mapOf("text" to prompt),
        )
        val layouts: List<Map<String, Any?>> = listOf(
            // Current docs: generationConfig.responseFormat.text { mimeType, schema }
            mapOf("responseFormat" to mapOf("text" to mapOf("mimeType" to "application/json", "schema" to schema))),
            // Long-standing SDK fields
            mapOf("responseMimeType" to "application/json", "responseJsonSchema" to schema),
            // JSON mode without a schema; the prompt carries the structure
            mapOf("responseMimeType" to "application/json"),
        )
        var last: GeminiResult<String>? = null
        for (config in layouts) {
            val body = MiniJson.stringify(mapOf("contents" to listOf(mapOf("parts" to parts)), "generationConfig" to config))
            val res = generate(key, model, body)
            if (res is GeminiResult.Ok) return res
            last = res
            val err = (res as GeminiResult.Err).error
            if (err.kind != GeminiErrorKind.BAD_REQUEST) return res
        }
        return last!!
    }

    // ------------------------------------------------------------------ internals

    private suspend fun generate(key: String, model: String, body: String): GeminiResult<String> {
        val url = "$baseUrl/models/${java.net.URLEncoder.encode(model, "UTF-8")}:generateContent"
        var attempt = 0
        while (true) {
            val res = request("POST", url, key, body)
            val http = when (res) {
                is GeminiResult.Err -> return res
                is GeminiResult.Ok -> res.value
            }
            if (http.code in 200..299) return extractText(http.body)
            val err = mapHttpError(http.code, http.body)
            val retryable = err.kind == GeminiErrorKind.SERVER || http.code == 408 || http.code == 504
            if (retryable && attempt < retryDelaysMs.size) {
                delay(retryDelaysMs[attempt])
                attempt++
                continue
            }
            return GeminiResult.Err(err)
        }
    }

    private fun extractText(body: String): GeminiResult<String> {
        val root = try {
            MiniJson.asMap(MiniJson.parse(body))
        } catch (e: JsonException) {
            null
        } ?: return GeminiResult.Err(GeminiError(GeminiErrorKind.EMPTY_RESPONSE, "Unreadable response"))
        val block = MiniJson.asString(MiniJson.asMap(root["promptFeedback"])?.get("blockReason"))
        if (block != null) return GeminiResult.Err(GeminiError(GeminiErrorKind.BLOCKED_CONTENT, "blockReason=$block"))
        val candidate = MiniJson.asMap(MiniJson.asList(root["candidates"])?.firstOrNull())
            ?: return GeminiResult.Err(GeminiError(GeminiErrorKind.EMPTY_RESPONSE, "No candidates"))
        val finish = MiniJson.asString(candidate["finishReason"])
        val sb = StringBuilder()
        for (p in MiniJson.asList(MiniJson.asMap(candidate["content"])?.get("parts")) ?: emptyList()) {
            val part = MiniJson.asMap(p) ?: continue
            if (part["thought"] == true) continue
            MiniJson.asString(part["text"])?.let { sb.append(it) }
        }
        if (sb.isBlank()) {
            val kind = if (finish == "SAFETY" || finish == "PROHIBITED_CONTENT" || finish == "BLOCKLIST") {
                GeminiErrorKind.BLOCKED_CONTENT
            } else {
                GeminiErrorKind.EMPTY_RESPONSE
            }
            return GeminiResult.Err(GeminiError(kind, "finishReason=$finish"))
        }
        return GeminiResult.Ok(sb.toString())
    }

    internal fun mapHttpError(code: Int, body: String): GeminiError {
        var status = ""
        var message = ""
        var reason = ""
        try {
            val err = MiniJson.asMap(MiniJson.asMap(MiniJson.parse(body))?.get("error"))
            if (err != null) {
                status = MiniJson.asString(err["status"]) ?: ""
                message = MiniJson.asString(err["message"]) ?: ""
                for (d in MiniJson.asList(err["details"]) ?: emptyList()) {
                    val r = MiniJson.asString(MiniJson.asMap(d)?.get("reason"))
                    if (r != null) reason = r
                }
            }
        } catch (e: JsonException) {
            // body wasn't JSON; fall through to status-code mapping
        }
        val lower = message.lowercase()
        val kind = when {
            reason == "API_KEY_INVALID" || lower.contains("api key not valid") -> GeminiErrorKind.INVALID_KEY
            lower.contains("api key expired") || lower.contains("key expired") || reason == "API_KEY_EXPIRED" -> GeminiErrorKind.EXPIRED_KEY
            code == 403 && lower.contains("leaked") -> GeminiErrorKind.KEY_BLOCKED
            code == 401 -> GeminiErrorKind.INVALID_KEY
            code == 403 || status == "PERMISSION_DENIED" -> GeminiErrorKind.KEY_RESTRICTED
            code == 429 || status == "RESOURCE_EXHAUSTED" -> GeminiErrorKind.QUOTA_EXCEEDED
            code == 404 -> GeminiErrorKind.MODEL_NOT_FOUND
            code == 408 || code == 504 -> GeminiErrorKind.TIMEOUT
            code >= 500 -> GeminiErrorKind.SERVER
            code == 400 && status == "FAILED_PRECONDITION" -> GeminiErrorKind.KEY_RESTRICTED
            code == 400 -> GeminiErrorKind.BAD_REQUEST
            else -> GeminiErrorKind.UNKNOWN
        }
        // Never echo the server message verbatim into logs/UI beyond a short, key-free snippet.
        val safe = message.replace(Regex("AIza[0-9A-Za-z_\\-]{10,}"), "[key]").take(160)
        return GeminiError(kind, "HTTP $code $status $reason $safe".trim(), code)
    }

    private suspend fun request(method: String, url: String, key: String, body: String?): GeminiResult<Http> {
        if (!isOnline()) return GeminiResult.Err(GeminiError(GeminiErrorKind.NO_NETWORK, "offline"))
        return try {
            GeminiResult.Ok(execute(method, url, key, body))
        } catch (e: CancellationException) {
            throw e
        } catch (e: SocketTimeoutException) {
            GeminiResult.Err(GeminiError(GeminiErrorKind.TIMEOUT, "socket timeout"))
        } catch (e: UnknownHostException) {
            GeminiResult.Err(GeminiError(GeminiErrorKind.NO_NETWORK, "unknown host"))
        } catch (e: ConnectException) {
            GeminiResult.Err(GeminiError(GeminiErrorKind.NO_NETWORK, "connect failed"))
        } catch (e: SSLException) {
            GeminiResult.Err(GeminiError(GeminiErrorKind.NO_NETWORK, "TLS failure"))
        } catch (e: IOException) {
            GeminiResult.Err(GeminiError(GeminiErrorKind.NO_NETWORK, "I/O error: ${e.javaClass.simpleName}"))
        }
    }

    private suspend fun execute(method: String, url: String, key: String, body: String?): Http =
        withContext(Dispatchers.IO) {
            val conn = URL(url).openConnection() as HttpURLConnection
            // HttpURLConnection can't be interrupted; disconnecting on cancel unblocks it.
            val handle = coroutineContext[Job]?.invokeOnCompletion { cause -> if (cause != null) conn.disconnect() }
            try {
                conn.requestMethod = method
                conn.connectTimeout = connectTimeoutMs
                conn.readTimeout = readTimeoutMs
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("x-goog-api-key", key)
                conn.setRequestProperty("Accept", "application/json")
                if (body != null) {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    val bytes = body.toByteArray(Charsets.UTF_8)
                    conn.setFixedLengthStreamingMode(bytes.size)
                    conn.outputStream.use { it.write(bytes) }
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                Http(code, stream?.use { readLimited(it) } ?: "")
            } finally {
                handle?.dispose()
                conn.disconnect()
            }
        }

    private fun readLimited(input: InputStream): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > MAX_RESPONSE_BYTES) throw IOException("Response too large")
            out.write(buf, 0, n)
        }
        return out.toString("UTF-8")
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
        private const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
    }
}
