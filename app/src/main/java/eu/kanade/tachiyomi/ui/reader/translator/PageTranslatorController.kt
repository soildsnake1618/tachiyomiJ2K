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
    private val contextMemory = ConcurrentHashMap<Triple<Long, String, String>, LinkedHashMap<String, List<String>>>()

    fun findCachedPage(mangaId: Long, pageKey: String, config: TranslatorConfig): PageTranslationResult? =
        cache.get(pageKey, config.targetLanguage)?.also { appendContext(mangaId, it) }

    suspend fun translatePage(
        mangaId: Long,
        pageKey: String,
        bitmap: Bitmap,
        config: TranslatorConfig,
        priorPageKeys: List<String> = emptyList(),
    ): PageTranslationResult {
        findCachedPage(mangaId, pageKey, config)?.let { return it }

        val key = Triple(mangaId, config.targetLanguage, config.model)
        val cachedPrior = priorPageKeys.mapNotNull { cache.get(it, config.targetLanguage) }
            .flatMap { contextLines(it) }
        val memory = contextMemory[key]?.let { pages ->
            synchronized(pages) { pages.filterKeys { it != pageKey }.values.flatten() }
        }.orEmpty()
        // Prefer preceding cached pages (even after restarting the reader) rather than future prefetch.
        val recent = (cachedPrior.ifEmpty { memory }).distinct().takeLast(24)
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
        contextMemory.keys.filter { it.first == mangaId }.forEach { contextMemory.remove(it) }
    }

    fun cancelAll() {
        inFlight.values.forEach { it.cancel() }
        inFlight.clear()
    }

    private fun contextLines(result: PageTranslationResult): List<String> = result.bubbles.map {
        "${it.original.take(300)} -> ${it.translated.take(300)}"
    }

    private fun appendContext(mangaId: Long, result: PageTranslationResult) {
        val key = Triple(mangaId, result.targetLanguage, result.model)
        val pages = contextMemory.getOrPut(key) { linkedMapOf() }
        synchronized(pages) {
            pages.remove(result.pageKey)
            pages[result.pageKey] = contextLines(result)
            while (pages.size > 4) pages.remove(pages.keys.first())
        }
    }
}
