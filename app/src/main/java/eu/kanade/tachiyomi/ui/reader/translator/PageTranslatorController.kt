package eu.kanade.tachiyomi.ui.reader.translator

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

class PageTranslatorController(
    context: Context,
    private val client: GeminiTranslatorClient = GeminiTranslatorClient(),
    private val cache: TranslationCache = TranslationCache(context),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Job>()

    /** Rolling memory per mangaId to preserve character names & Vietnamese pronouns. */
    private val contextMemory = ConcurrentHashMap<Long, MutableList<String>>()

    suspend fun translatePage(
        mangaId: Long,
        pageKey: String,
        bitmap: Bitmap,
        config: TranslatorConfig,
    ): PageTranslationResult {
        cache.get(pageKey, config.targetLanguage)?.let { cached ->
            appendContext(mangaId, cached)
            return cached
        }

        val recent = contextMemory[mangaId]?.toList().orEmpty()
        val result = client.translatePage(
            bitmap = bitmap,
            pageKey = pageKey,
            config = config,
            recentContextLines = recent,
        )
        cache.put(result)
        appendContext(mangaId, result)
        return result
    }

    fun prefetch(
        mangaId: Long,
        pageKey: String,
        bitmapProvider: () -> Bitmap?,
        config: TranslatorConfig,
    ) {
        if (!config.enabled || config.apiKey.isBlank()) return
        if (cache.get(pageKey, config.targetLanguage) != null) return
        if (inFlight.containsKey(pageKey)) return

        val job = scope.launch {
            try {
                val bmp = bitmapProvider() ?: return@launch
                translatePage(mangaId, pageKey, bmp, config)
            } catch (_: Throwable) {
                // Silent failure for background prefetch
            } finally {
                inFlight.remove(pageKey)
            }
        }
        inFlight[pageKey] = job
    }

    fun clearMangaContext(mangaId: Long) {
        contextMemory.remove(mangaId)
    }

    fun cancelAll() {
        inFlight.values.forEach { it.cancel() }
        inFlight.clear()
    }

    private fun appendContext(mangaId: Long, result: PageTranslationResult) {
        val list = contextMemory.getOrPut(mangaId) { mutableListOf() }
        synchronized(list) {
            result.bubbles.forEach { b ->
                list.add("${b.original} -> ${b.translated}")
            }
            while (list.size > 24) {
                list.removeAt(0)
            }
        }
    }
}
