package eu.kanade.tachiyomi.ui.reader.translator

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.loader.HttpPageLoader
import eu.kanade.tachiyomi.source.model.Page
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** One session per ReaderActivity. No API credentials are stored in the repository or APK. */
class ReaderTranslationSession(context: Context, private val scope: CoroutineScope) {
    private val prefs = context.getSharedPreferences("gemini_reader_private", Context.MODE_PRIVATE)
    private val client = PageTranslatorController(context.applicationContext)
    private val mutex = Mutex()
    private var prefetchJob: Job? = null
    private var prefetchTarget: ReaderPage? = null
    data class State(val config: TranslatorConfig, val page: ReaderPage? = null, val spread: Boolean = false)
    val state = MutableStateFlow(State(readConfig()))

    fun select(page: ReaderPage, spread: Boolean) {
        if (state.value.page === page && state.value.spread == spread) return
        // If the next page is already being translated, let the foreground reader reuse it.
        // Jumping elsewhere or entering a spread still cancels obsolete background work.
        val reuse = !spread && page.firstHalf == null && prefetchJob?.isActive == true &&
            prefetchTarget?.isFromSamePage(page) == true
        if (!reuse) stopPrefetch()
        state.value = state.value.copy(page = page, spread = spread)
    }

    fun configure(config: TranslatorConfig) {
        val key = config.apiKey.trim()
        val encoded = if (key.isEmpty()) "" else encrypt(key)
        prefs.edit().putString("gemini_api_key", encoded)
            .putString("gemini_target_lang", config.targetLanguage)
            .putString("gemini_model", config.model)
            .putBoolean("gemini_enabled", config.enabled && key.isNotEmpty()).apply()
        stopPrefetch()
        state.value = state.value.copy(config = config.copy(apiKey = key, enabled = config.enabled && key.isNotEmpty()))
    }

    fun setEnabled(enabled: Boolean) {
        val current = state.value.config
        prefs.edit().putBoolean("gemini_enabled", enabled && current.apiKey.isNotBlank()).apply()
        stopPrefetch()
        state.value = state.value.copy(config = current.copy(enabled = enabled && current.apiKey.isNotBlank()))
    }

    fun isSelected(page: ReaderPage): Boolean =
        state.value.page?.isFromSamePage(page) == true && state.value.page?.firstHalf == page.firstHalf

    private fun pageKey(page: ReaderPage, config: TranslatorConfig): String {
        val chapter = page.chapter.chapter
        return "v2:${chapter.manga_id ?: 0L}:${chapter.id}:${page.index}:${page.imageUrl.orEmpty()}:${config.model}"
    }

    suspend fun translate(page: ReaderPage, config: TranslatorConfig): PageTranslationResult =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val manga = page.chapter.chapter.manga_id ?: 0L
                val key = pageKey(page, config)
                client.findCachedPage(manga, key, config)?.let { return@withLock it }
                val priorPageKeys = page.chapter.pages.orEmpty().filter { it.index < page.index }
                    .sortedBy { it.index }.takeLast(3).map { pageKey(it, config) }
                val stream = page.stream ?: error("Trang chưa tải xong.")
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                stream().use { BitmapFactory.decodeStream(it, null, bounds) }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) error("Không đọc được ảnh.")
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / sample > config.maxImageDimensionPx * 2) sample *= 2
                val opts = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }
                val bitmap = stream().use { BitmapFactory.decodeStream(it, null, opts) } ?: error("Không đọc được ảnh.")
                try { client.translatePage(manga, key, bitmap, config, priorPageKeys) } finally { bitmap.recycle() }
            }
        }

    private fun stopPrefetch() {
        prefetchJob?.cancel()
        prefetchJob = null
        prefetchTarget = null
    }

    fun prefetchAfter(page: ReaderPage, config: TranslatorConfig) {
        if (!config.enabled || !isSelected(page) || state.value.spread) return
        stopPrefetch()
        prefetchJob = scope.launch {
            val pages = page.chapter.pages.orEmpty()
            val upcoming = pages.filter { it.index > page.index }.sortedBy { it.index }.take(3)
            for (next in upcoming) {
                if (!isSelected(page) || state.value.config != config || state.value.spread) return@launch
                if (next.firstHalf != null) continue
                prefetchTarget = next
                try {
                    // Reader's normal image preloader often already has these pages. On an
                    // online chapter request just the missing image at low priority, not the
                    // whole chapter. Stop waiting after 25 seconds rather than hogging the queue.
                    val imageReady = next.statusFlow.value == Page.State.READY && next.stream != null
                    if (!imageReady) {
                        val loader = next.chapter.pageLoader as? HttpPageLoader ?: continue
                        val ready = withTimeoutOrNull(25_000) { loader.awaitTranslationImage(next) } == true
                        if (!ready || next.stream == null) continue
                    }
                    if (state.value.config != config || state.value.spread ||
                        (!isSelected(page) && !isSelected(next))) return@launch
                    translate(next, config)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Avoid sending additional requests after a quota or service failure.
                    return@launch
                }
            }
        }
    }

    private fun readConfig(): TranslatorConfig {
        val key = runCatching { decrypt(prefs.getString("gemini_api_key", "").orEmpty()) }.getOrDefault("")
        return TranslatorConfig(
            apiKey = key,
            model = prefs.getString("gemini_model", "gemini-3.5-flash-lite").orEmpty(),
            targetLanguage = prefs.getString("gemini_target_lang", "Vietnamese").orEmpty(),
            enabled = key.isNotEmpty() && prefs.getBoolean("gemini_enabled", false),
        )
    }

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("tachi_gemini_v1", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder("tachi_gemini_v1", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(cipher.doFinal(value.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String {
        if (value.isEmpty()) return ""
        val (iv, data) = value.split(":", limit = 2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
        return cipher.doFinal(Base64.decode(data, Base64.NO_WRAP)).toString(Charsets.UTF_8)
    }
}
