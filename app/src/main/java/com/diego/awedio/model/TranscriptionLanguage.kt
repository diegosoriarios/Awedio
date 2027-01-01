package com.diego.awedio.model

import android.content.Context
import com.diego.awedio.R
import java.util.Locale

data class TranscriptionLanguage(
    val prefValue: String,
    val code: String? = null,
    val isAuto: Boolean = false,
    val isDevice: Boolean = false
) {
    fun label(context: Context, locale: Locale = Locale.getDefault()): String = when {
        isDevice -> context.getString(R.string.lang_device)
        isAuto -> context.getString(R.string.lang_auto)
        else -> LanguageNames.displayName(code ?: prefValue, locale)
    }

    companion object {
        const val PREF_KEY = "transcription_language"

        private val WHISPER_DEVICE_CODES = setOf("en", "pt", "es")

        val DEVICE = TranscriptionLanguage("device", isDevice = true)
        val AUTO = TranscriptionLanguage("auto", isAuto = true)

        fun explicit(code: String): TranscriptionLanguage =
            TranscriptionLanguage(code, code = code)

        fun fromPref(value: String?, availableCodes: Set<String>): TranscriptionLanguage {
            if (value == null || value == "device") return DEVICE
            if (value == "auto") return AUTO
            val normalized = LanguageNames.normalize(value)
            val match = availableCodes.firstOrNull {
                LanguageNames.normalize(it) == normalized
            }
            return if (match != null) explicit(match) else DEVICE
        }

        fun whisperCode(language: TranscriptionLanguage, deviceLanguage: String): String = when {
            language.isAuto -> "auto"
            language.isDevice -> if (deviceLanguage in WHISPER_DEVICE_CODES) deviceLanguage else "auto"
            else -> language.code?.substringBefore('-')?.lowercase(Locale.US) ?: "auto"
        }

        fun resolveDeviceCode(
            catalog: TinyAsrCatalog?,
            locale: Locale = Locale.getDefault()
        ): String? {
            if (catalog == null) return null
            val language = locale.language.lowercase(Locale.US)
            if (language.isEmpty()) return null
            val script = locale.script
            val country = locale.country.uppercase(Locale.US)
            val candidates = mutableListOf<String>()
            candidates += locale.toLanguageTag()
            if (script.isNotEmpty()) candidates += "$language-$script"
            if (language == "zh") {
                if (country in setOf("TW", "HK", "MO")) candidates += "zh-Hant"
                else candidates += "zh-Hans"
            }
            candidates += language
            return candidates.firstNotNullOfOrNull { catalog.canonicalCode(it) }
        }
    }
}
