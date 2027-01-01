package eu.kanade.tachiyomi.ui.reader.translator

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

class TranslationCache(context: Context) {

    private val cacheDir = File(context.cacheDir, "ai_translations").apply { mkdirs() }

    private fun fileFor(pageKey: String, targetLanguage: String): File {
        val raw = "$targetLanguage::$pageKey"
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(cacheDir, "$hash.json")
    }

    fun get(pageKey: String, targetLanguage: String): PageTranslationResult? {
        val file = fileFor(pageKey, targetLanguage)
        if (!file.exists()) return null
        return runCatching {
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            val arr = obj.getJSONArray("bubbles")
            val bubbles = buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val b = arr.getJSONObject(i)
                    val box = b.getJSONArray("box_2d")
                    add(
                        TranslatedBubble(
                            ymin = box.getInt(0),
                            xmin = box.getInt(1),
                            ymax = box.getInt(2),
                            xmax = box.getInt(3),
                            original = b.optString("original", ""),
                            translated = b.optString("translated", ""),
                            bgColorHex = b.optString("bg_color", "#FFFFFF"),
                            textColorHex = b.optString("text_color", "#111111"),
                            align = b.optString("align", "center"),
                        )
                    )
                }
            }
            PageTranslationResult(
                pageKey = obj.getString("pageKey"),
                targetLanguage = obj.getString("targetLanguage"),
                model = obj.optString("model", "gemini-3.5-flash-lite"),
                bubbles = bubbles,
            )
        }.getOrNull()
    }

    fun put(result: PageTranslationResult) {
        val file = fileFor(result.pageKey, result.targetLanguage)
        val arr = JSONArray()
        for (b in result.bubbles) {
            arr.put(
                JSONObject().apply {
                    put("box_2d", JSONArray(listOf(b.ymin, b.xmin, b.ymax, b.xmax)))
                    put("original", b.original)
                    put("translated", b.translated)
                    put("bg_color", b.bgColorHex)
                    put("text_color", b.textColorHex)
                    put("align", b.align)
                }
            )
        }
        val root = JSONObject().apply {
            put("pageKey", result.pageKey)
            put("targetLanguage", result.targetLanguage)
            put("model", result.model)
            put("bubbles", arr)
        }
        file.writeText(root.toString(), Charsets.UTF_8)
    }

    fun clearAll() {
        cacheDir.listFiles()?.forEach { it.delete() }
    }
}
