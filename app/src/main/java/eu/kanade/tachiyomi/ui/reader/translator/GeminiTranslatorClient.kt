package eu.kanade.tachiyomi.ui.reader.translator

import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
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
        val bodyJson = buildRequestJson(imageBase64, systemPrompt)

        val url = "https://generativelanguage.googleapis.com/v1beta/models/" +
            "${config.model}:generateContent"

        val request = Request.Builder()
            .url(url)
            .header("x-goog-api-key", config.apiKey.trim())
            .post(bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        okHttpClient.newCall(request).execute().use { response ->
            val rawBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("Gemini API HTTP ${response.code}")
            }
            val bubbles = parseBubblesFromResponse(rawBody)
            PageTranslationResult(
                pageKey = pageKey,
                targetLanguage = config.targetLanguage,
                model = config.model,
                bubbles = bubbles,
            )
        }
    }

    private fun buildSystemPrompt(targetLanguage: String, recentContextLines: List<String>): String {
        val contextBlock = if (recentContextLines.isNotEmpty()) {
            "Recent translated dialogue for consistent names & pronouns:\n" +
                recentContextLines.takeLast(12).joinToString("\n")
        } else {
            "No prior page context yet."
        }

        return """
            You are an expert manga/manhwa/manhua/comic translator (similar to Fumetto).
            Detect every readable speech bubble, caption box, and important narrative text on the page.
            Translate each text region naturally into $targetLanguage so it reads like real comic dialogue.
            Rules:
            - Keep character names, honorifics/relationship pronouns (xưng hô), and tone consistent with the context below.
            - Ignore tiny watermarks, page numbers, and pure background noise unless meaningful.
            - Return box_2d as normalized [ymin, xmin, ymax, xmax] integers in 0..1000 tightly covering the text area inside the bubble.
            - Estimate bg_color (hex, e.g. #FFFFFF) and text_color (hex, e.g. #111111) so the overlay blends cleanly into the bubble.
            $contextBlock
        """.trimIndent()
    }

    private fun buildRequestJson(imageBase64: String, systemPrompt: String): JSONObject {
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
                    put(
                        "thinkingConfig",
                        JSONObject().put("thinkingLevel", "minimal")
                    )
                }
            )
        }
    }

    private fun parseBubblesFromResponse(rawBody: String): List<TranslatedBubble> {
        val root = JSONObject(rawBody)
        val candidates = root.optJSONArray("candidates") ?: error("Gemini không trả về bản dịch.")
        if (candidates.length() == 0) error("Gemini không trả về bản dịch.")

        val text = candidates.getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")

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
