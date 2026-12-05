package io.github.alexeikramm.sovereign.asr

import io.github.alexeikramm.sovereign.data.AppSettings

/**
 * A speech-recognition language supported by Nemotron 3.5 streaming ASR.
 *
 * [code] is `"auto"` or the base ISO-639-1 code (e.g. `"en"`, `"ru"`, `"de"`). `sherpa-onnx`'s
 * `OnlineTransducerNeMoModel` registers base-language aliases automatically from the encoder's
 * `prompt_dictionary` (e.g. `"en"` → `en-US`, `"ru"` → `ru-RU`, `"nb"` → `nb-NO`), so base codes
 * condition Nemotron's `prompt_index` tensor directly while staying compatible with Whisper and
 * [AppSettings.language]'s ISO-639-1 contract.
 */
data class AsrLanguage(
    val code: String,
    val label: String,
    val nativeName: String = "",
) {
    /** Display string for pickers: `"English"` or `"Russian (Русский)"` when distinct. */
    val displayLabel: String
        get() = if (nativeName.isNotEmpty() && !nativeName.equals(label, ignoreCase = true)) {
            "$label ($nativeName)"
        } else {
            label
        }
}

/**
 * Production-ready languages for NVIDIA Nemotron 3.5 ASR Streaming (0.6B).
 *
 * Derived from the official `nvidia/nemotron-3.5-asr-streaming-0.6b` model card (32 production-ready
 * language-locales across 28 base languages; the 8 adaptation-ready locales are omitted because they
 * are not tuned for out-of-the-box transcription).
 */
object AsrLanguages {

    val AUTO = AsrLanguage(code = AppSettings.LANGUAGE_AUTO, label = "Auto-detect")
    val ENGLISH = AsrLanguage(code = "en", label = "English")
    val RUSSIAN = AsrLanguage(code = "ru", label = "Russian", nativeName = "Русский")

    /**
     * All selectable options: [AUTO] first, then [ENGLISH] and [RUSSIAN] pinned for quick access,
     * followed by the remaining Nemotron 3.5 production languages in alphabetical order.
     */
    val ALL: List<AsrLanguage> = listOf(
        AUTO,
        ENGLISH,
        RUSSIAN,
        AsrLanguage("ar", "Arabic", "العربية"),
        AsrLanguage("bg", "Bulgarian", "Български"),
        AsrLanguage("zh", "Chinese (Mandarin)", "中文"),
        AsrLanguage("hr", "Croatian", "Hrvatski"),
        AsrLanguage("cs", "Czech", "Čeština"),
        AsrLanguage("da", "Danish", "Dansk"),
        AsrLanguage("nl", "Dutch", "Nederlands"),
        AsrLanguage("et", "Estonian", "Eesti"),
        AsrLanguage("fi", "Finnish", "Suomi"),
        AsrLanguage("fr", "French", "Français"),
        AsrLanguage("de", "German", "Deutsch"),
        AsrLanguage("hi", "Hindi", "हिन्दी"),
        AsrLanguage("hu", "Hungarian", "Magyar"),
        AsrLanguage("it", "Italian", "Italiano"),
        AsrLanguage("ja", "Japanese", "日本語"),
        AsrLanguage("ko", "Korean", "한국어"),
        AsrLanguage("nb", "Norwegian Bokmål", "Norsk bokmål"),
        AsrLanguage("pl", "Polish", "Polski"),
        AsrLanguage("pt", "Portuguese", "Português"),
        AsrLanguage("ro", "Romanian", "Română"),
        AsrLanguage("sk", "Slovak", "Slovenčina"),
        AsrLanguage("es", "Spanish", "Español"),
        AsrLanguage("sv", "Swedish", "Svenska"),
        AsrLanguage("tr", "Turkish", "Türkçe"),
        AsrLanguage("uk", "Ukrainian", "Українська"),
        AsrLanguage("vi", "Vietnamese", "Tiếng Việt"),
    )

    private val byCodeMap: Map<String, AsrLanguage> = ALL.associateBy { it.code }

    /**
     * Resolves a stored language string (e.g. `"en"`, `"en-US"`, `"ru_RU"`, `"auto"`, or blank) to
     * its catalog entry, falling back to [AUTO] for unknown or blank values.
     */
    fun byCode(raw: String?): AsrLanguage {
        val normalized = raw
            ?.trim()
            ?.replace('_', '-')
            ?.lowercase()
            .orEmpty()
        if (normalized.isEmpty() || normalized == AppSettings.LANGUAGE_AUTO) return AUTO
        byCodeMap[normalized]?.let { return it }
        val base = normalized.substringBefore('-')
        return byCodeMap[base] ?: AUTO
    }

    /** Normalized code suitable for `OnlineStream.setOption("language", ...)`. */
    fun normalizeForStream(raw: String?): String = byCode(raw).code
}
