package eu.kanade.tachiyomi.ui.reader.translator

data class TranslatedBubble(
    /** Normalized [ymin, xmin, ymax, xmax] in range 0..1000 */
    val ymin: Int,
    val xmin: Int,
    val ymax: Int,
    val xmax: Int,
    val original: String,
    val translated: String,
    val bgColorHex: String = "#FFFFFF",
    val textColorHex: String = "#111111",
    val align: String = "center",
)

data class PageTranslationResult(
    val pageKey: String,
    val targetLanguage: String,
    val model: String,
    val bubbles: List<TranslatedBubble>,
)

data class TranslatorConfig(
    val apiKey: String,
    val model: String = "gemini-3.5-flash-lite",
    val targetLanguage: String = "Vietnamese",
    val maxImageDimensionPx: Int = 1280,
    val jpegQuality: Int = 82,
    val enabled: Boolean = false,
)
