package eu.kanade.tachiyomi.ui.reader.translator

import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

class GeminiTranslatorClient(
    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .callTimeout(150, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build(),
) {

    suspend fun translatePage(
        bitmap: Bitmap,
        pageKey: String,
        config: TranslatorConfig,
        recentContextLines: List<String> = emptyList(),
    ): PageTranslationResult = withContext(Dispatchers.IO) {
        require(config.apiKey.isNotBlank()) { "Thiếu Gemini API Key." }

        val jpegBytes = encodeDownscaledJpeg(
            source = bitmap,
            maxDimension = config.maxImageDimensionPx,
            quality = config.jpegQuality,
        )
        val imageBase64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)

        val systemPrompt = buildSystemPrompt(config.targetLanguage, recentContextLines)
        val bodyJson = buildRequestJson(imageBase64, systemPrompt, config.model)

        val url = "https://generativelanguage.googleapis.com/v1beta/models/" +
            "${config.model}:generateContent"

        val request = Request.Builder()
            .url(url)
            .header("x-goog-api-key", config.apiKey.trim())
            .post(bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val rawBody = executeRequest(request)
        val bubbles = parseBubblesFromResponse(rawBody)
        PageTranslationResult(
            pageKey = pageKey,
            targetLanguage = config.targetLanguage,
            model = config.model,
            bubbles = bubbles,
        )
    }

    // Cancel obsolete prefetch/translation as soon as the user advances or switches model.
    private suspend fun executeRequest(request: Request): String = suspendCancellableCoroutine { continuation ->
        val call = okHttpClient.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!continuation.isActive) return
                val message = if (e is InterruptedIOException) {
                    "Gemini phản hồi quá chậm hoặc kết nối hết thời gian chờ. Thử lại hoặc chọn model Lite."
                } else {
                    "Không kết nối được Gemini. Kiểm tra mạng rồi thử lại."
                }
                continuation.resumeWithException(IOException(message, e))
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!continuation.isActive) return
                    try {
                        if (!it.isSuccessful) throw IOException(apiError(it.code))
                        continuation.resume(it.body?.string().orEmpty())
                    } catch (e: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(
                            if (e is InterruptedIOException) IOException("Gemini phản hồi quá chậm. Thử lại hoặc chọn model Lite.", e) else e
                        )
                    }
                }
            }
        })
    }

    private fun apiError(code: Int): String = when (code) {
        400 -> "Gemini HTTP 400: model hoặc cấu hình không tương thích."
        401, 403 -> "Gemini HTTP $code: kiểm tra API key và quyền sử dụng model."
        404 -> "Gemini HTTP 404: tên model sai hoặc chưa được cấp quyền."
        429 -> "Gemini HTTP 429: đã chạm giới hạn lượt dịch/token. Đợi hoặc đổi model có quota."
        500, 502, 503, 504 -> "Gemini HTTP $code: máy chủ bận hoặc phản hồi lỗi; thử lại sau."
        else -> "Gemini API HTTP $code"
    }

    private fun buildSystemPrompt(targetLanguage: String, recentContextLines: List<String>): String {
        val contextBlock = if (recentContextLines.isNotEmpty()) {
            "Recent translated dialogue for consistent names & pronouns:\n" +
                recentContextLines.takeLast(24).joinToString("\n")
        } else {
            "No prior page context yet."
        }

        return """
            You are an expert manga/manhwa/manhua/comic translator (similar to Fumetto).
            Detect every readable speech bubble, caption box, and important narrative text on the page.
            Translate each text region naturally into $targetLanguage so it reads like real comic dialogue.
            Rules:
            - Use the recent source-to-translation pairs as reference only. Keep established names, titles, terminology, and forms of address consistent. Preserve proper names in their established spelling; do not literally translate or invent names. Infer speakers and relationships from the artwork and surrounding dialogue. For Vietnamese, use idiomatic forms of address appropriate to relationships, rank and tone; avoid unnatural word-for-word translation. Preserve jokes, emotion and register without adding information. Do not translate unseen or illegible text.
            - Ignore tiny watermarks, page numbers, and pure background noise unless meaningful.
            - Return box_2d as normalized [ymin, xmin, ymax, xmax] integers in 0..1000 tightly covering the text area inside the bubble.
            - Estimate bg_color (hex, e.g. #FFFFFF) and text_color (hex, e.g. #111111) so the overlay blends cleanly into the bubble.
            $contextBlock
        """.trimIndent()
    }

    private fun buildRequestJson(imageBase64: String, systemPrompt: String, model: String): JSONObject {
        val bubbleProperties = JSONObject().apply {
            put(
                "box_2d",
                JSONObject().apply {
                    put("type", "ARRAY")
                    put("items", JSONObject().put("type", "INTEGER"))
                }
            )
            put("original", JSONObject().put("type", "STRING"))
            put("translated", JSONObject().put("type", "STRING"))
            put("bg_color", JSONObject().put("type", "STRING"))
            put("text_color", JSONObject().put("type", "STRING"))
            put("align", JSONObject().put("type", "STRING"))
        }

        val responseSchema = JSONObject().apply {
            put("type", "OBJECT")
            put(
                "properties",
                JSONObject().put(
                    "bubbles",
                    JSONObject().apply {
                        put("type", "ARRAY")
                        put(
                            "items",
                            JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", bubbleProperties)
                                put("required", JSONArray(listOf("box_2d", "original", "translated", "bg_color", "text_color")))
                            }
                        )
                    }
                )
            )
            put("required", JSONArray(listOf("bubbles")))
        }

        val parts = JSONArray().apply {
            put(
                JSONObject().put(
                    "inline_data",
                    JSONObject().apply {
                        put("mime_type", "image/jpeg")
                        put("data", imageBase64)
                    }
                )
            )
            put(JSONObject().put("text", "Detect and translate all comic bubbles on this page."))
        }

        return JSONObject().apply {
            put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            put(
                "generationConfig",
                JSONObject().apply {
                    put("responseMimeType", "application/json")
                    put("responseSchema", responseSchema)
                    // 3.8 Flash rejects MINIMAL; Helium accepts LOW for contextual translation.
                    when {
                        model.startsWith("gemini-3.5-flash-lite") || model.startsWith("gemini-3.1-flash-lite") ->
                            put("thinkingConfig", JSONObject().put("thinkingLevel", "minimal"))
                        model == "gemini-helium" || model.startsWith("gemini-3.8-flash") ||
                            model.startsWith("gemini-3.6-flash") || model.startsWith("gemini-4-") ||
                            model.startsWith("gemini-3.1-pro") ->
                            put("thinkingConfig", JSONObject().put("thinkingLevel", "low"))
                        // Leave unrecognized models to their native defaults.
                        else -> Unit
                    }
                }
            )
        }
    }

    private fun parseBubblesFromResponse(rawBody: String): List<TranslatedBubble> {
        val root = JSONObject(rawBody)
        val candidates = root.optJSONArray("candidates") ?: error("Gemini không trả về bản dịch.")
        if (candidates.length() == 0) error("Gemini không trả về bản dịch.")

        val candidate = candidates.getJSONObject(0)
        val finishReason = candidate.optString("finishReason")
        if (finishReason.isNotBlank() && finishReason != "STOP") {
            error("Gemini chưa hoàn tất bản dịch ($finishReason). Thử lại hoặc đổi model.")
        }
        val parts = candidate.optJSONObject("content")?.optJSONArray("parts")
            ?: error("Gemini không trả về nội dung bản dịch.")
        // Some reasoning models return thought parts first; only read final answer text.
        val text = buildString {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (!part.optBoolean("thought", false)) append(part.optString("text", ""))
            }
        }
        if (text.isBlank()) error("Gemini không trả về văn bản bản dịch.")

        val payload = JSONObject(text)
        val arr = payload.optJSONArray("bubbles") ?: error("Gemini trả dữ liệu không hợp lệ.")
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val b = arr.getJSONObject(i)
                val box = b.optJSONArray("box_2d") ?: continue
                if (box.length() != 4) continue
                if (box.optInt(2) <= box.optInt(0) || box.optInt(3) <= box.optInt(1)) continue
                val translated = b.optString("translated", "").trim()
                if (translated.isEmpty()) continue
                add(
                    TranslatedBubble(
                        ymin = box.getInt(0).coerceIn(0, 1000),
                        xmin = box.getInt(1).coerceIn(0, 1000),
                        ymax = box.getInt(2).coerceIn(0, 1000),
                        xmax = box.getInt(3).coerceIn(0, 1000),
                        original = b.optString("original", ""),
                        translated = translated,
                        bgColorHex = b.optString("bg_color", "#FFFFFF"),
                        textColorHex = b.optString("text_color", "#111111"),
                        align = b.optString("align", "center"),
                    )
                )
            }
        }
    }

    private fun encodeDownscaledJpeg(source: Bitmap, maxDimension: Int, quality: Int): ByteArray {
        val width = source.width
        val height = source.height
        val maxSide = maxOf(width, height)
        val scaled = if (maxSide > maxDimension) {
            val scale = maxDimension.toFloat() / maxSide.toFloat()
            Bitmap.createScaledBitmap(
                source,
                (width * scale).toInt().coerceAtLeast(1),
                (height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            source
        }

        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
        if (scaled !== source) {
            scaled.recycle()
        }
        return out.toByteArray()
    }
}
