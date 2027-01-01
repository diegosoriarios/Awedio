package com.diego.awedio.model

import android.content.Context
import com.diego.awedio.R
import com.diego.awedio.util.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

object LanguageNames {
    fun normalize(code: String): String =
        code.trim().lowercase(Locale.US).replace('_', '-')

    fun displayName(code: String, locale: Locale = Locale.getDefault()): String {
        val normalized = code.replace('_', '-')
        val baseCode = normalized.substringBefore('-')
        val baseLocale = Locale.forLanguageTag(baseCode)
        val rawBase = baseLocale.getDisplayLanguage(locale)
        val baseName = capitalize(rawBase.ifBlank { baseCode }, locale)
        if (!normalized.contains('-')) return baseName

        val tagLocale = runCatching { Locale.forLanguageTag(normalized) }.getOrNull()
        val suffixParts = mutableListOf<String>()
        if (tagLocale != null) {
            if (tagLocale.script.isNotEmpty()) {
                suffixParts += capitalize(tagLocale.getDisplayScript(locale), locale)
            }
            if (tagLocale.country.isNotEmpty()) {
                suffixParts += capitalize(tagLocale.getDisplayCountry(locale), locale)
            }
        }
        if (suffixParts.isEmpty()) {
            suffixParts += normalized.substringAfter('-')
        }
        return "$baseName (${suffixParts.joinToString(", ")})"
    }

    private fun capitalize(value: String, locale: Locale): String =
        if (value.isEmpty()) value
        else value.replaceFirstChar { if (it.isLowerCase()) it.titlecase(locale) else it.toString() }
}

data class TinyAsrCatalogEntry(
    val languages: List<String>,
    val url: String,
    val version: Int
)

data class TinyAsrHelpers(
    val vad: TinyAsrCatalogEntry?,
    val lid: TinyAsrCatalogEntry?,
    val para: TinyAsrCatalogEntry?
)

data class TinyAsrModelDef(
    val fileName: String,
    val url: String,
    val version: Int,
    override val languages: List<String>,
    override val displayName: String
) : SpeechModelDef {
    override val id: String
        get() = "tinyasr:$fileName"
    override val sizeLabel: String
        get() = "~35MB"
    override val speedLabelRes: Int
        get() = R.string.speed_fast
    override val minRamGb: Int
        get() = 1
    override val recommended: Boolean
        get() = false
    override val engine: AsrEngine
        get() = AsrEngine.TINYASR
}

data class TinyAsrCatalog(
    val models: List<TinyAsrModelDef>,
    private val modelForCode: Map<String, TinyAsrModelDef>,
    private val codeByNormalized: Map<String, String>,
    val helpers: TinyAsrHelpers
) {
    val languageCodes: List<String>
        get() = codeByNormalized.values.toList()

    fun modelForLanguage(code: String?): TinyAsrModelDef? =
        code?.let { modelForCode[LanguageNames.normalize(it)] }

    fun canonicalCode(code: String): String? =
        codeByNormalized[LanguageNames.normalize(code)]

    fun modelById(id: String): TinyAsrModelDef? =
        models.firstOrNull { it.id == id }

    fun languageForModel(code: String, model: TinyAsrModelDef): String =
        model.languages.firstOrNull { LanguageNames.normalize(it) == LanguageNames.normalize(code) }
            ?: model.languages.firstOrNull()
            ?: code
}

object TinyAsrCatalogParser {
    private val HELPER_CODES = setOf("tinylid", "tinypar", "silero-vad")

    fun parse(json: String, libVersion: Int, locale: Locale = Locale.getDefault()): TinyAsrCatalog {
        val array = JSONArray(json)
        val entries = mutableListOf<TinyAsrCatalogEntry>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val langArray = obj.optJSONArray("languages") ?: continue
            val languages = mutableListOf<String>()
            for (j in 0 until langArray.length()) {
                val code = langArray.optString(j, "")
                if (code.isNotEmpty()) languages += code
            }
            val url = obj.optString("model", "")
            val version = obj.optInt("version", 0)
            if (languages.isEmpty() || url.isEmpty()) continue
            entries += TinyAsrCatalogEntry(languages, url, version)
        }

        val helperBest = mutableMapOf<String, TinyAsrCatalogEntry>()
        val winnerByNormalized = linkedMapOf<String, Pair<String, TinyAsrCatalogEntry>>()

        for (entry in entries) {
            if (entry.version > libVersion) continue
            val helperCode = entry.languages.singleOrNull()?.lowercase(Locale.US)
            if (helperCode != null && helperCode in HELPER_CODES) {
                val current = helperBest[helperCode]
                if (current == null || entry.version > current.version) {
                    helperBest[helperCode] = entry
                }
                continue
            }
            for (code in entry.languages) {
                val normalized = LanguageNames.normalize(code)
                val current = winnerByNormalized[normalized]
                if (current == null || entry.version > current.second.version) {
                    winnerByNormalized[normalized] = code to entry
                }
            }
        }

        val defsByUrl = linkedMapOf<String, TinyAsrModelDef>()
        val modelForCode = linkedMapOf<String, TinyAsrModelDef>()
        val codeByNormalized = linkedMapOf<String, String>()

        for ((normalized, pair) in winnerByNormalized) {
            val (originalCode, entry) = pair
            val def = defsByUrl.getOrPut(entry.url) { buildModelDef(entry, locale) }
            modelForCode[normalized] = def
            codeByNormalized[normalized] = originalCode
        }

        val usedUrls = defsByUrl.keys
        val models = entries
            .asSequence()
            .filter { entry ->
                val helperCode = entry.languages.singleOrNull()?.lowercase(Locale.US)
                !(helperCode != null && helperCode in HELPER_CODES) && entry.url in usedUrls
            }
            .distinctBy { it.url }
            .mapNotNull { defsByUrl[it.url] }
            .toList()

        return TinyAsrCatalog(
            models = models,
            modelForCode = modelForCode,
            codeByNormalized = codeByNormalized,
            helpers = TinyAsrHelpers(
                vad = helperBest["silero-vad"],
                lid = helperBest["tinylid"],
                para = helperBest["tinypar"]
            )
        )
    }

    private fun buildModelDef(entry: TinyAsrCatalogEntry, locale: Locale): TinyAsrModelDef {
        val fileName = entry.url.substringAfterLast('/').let {
            if (it.endsWith(".gz")) it.dropLast(3) else it
        }
        val languageNames = entry.languages.joinToString(", ") {
            LanguageNames.displayName(it, locale)
        }
        return TinyAsrModelDef(
            fileName = fileName,
            url = entry.url,
            version = entry.version,
            languages = entry.languages,
            displayName = "TinyASR ($languageNames)"
        )
    }
}

object TinyAsrCatalogRepository {
    private const val TAG = "TinyAsrCatalog"
    private const val CATALOG_URL =
        "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models.json"
    private const val CACHE_MAX_AGE_MS = 24 * 60 * 60 * 1000L
    private const val CACHE_DIR = "models/tinyasr"
    private const val CACHE_FILE = "models.json"

    fun loadBundled(
        context: Context,
        libVersion: Int,
        locale: Locale = Locale.getDefault()
    ): TinyAsrCatalog {
        val json = runCatching {
            context.assets.open("tinyasr_models.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull()
        if (json != null) {
            runCatching { TinyAsrCatalogParser.parse(json, libVersion, locale) }
                .onFailure { AppLogger.e(TAG, "Failed to parse bundled catalog: ${it.message}", it) }
                .getOrNull()?.let { return it }
        }
        return TinyAsrCatalog(emptyList(), emptyMap(), emptyMap(), TinyAsrHelpers(null, null, null))
    }

    suspend fun refresh(
        context: Context,
        libVersion: Int,
        locale: Locale = Locale.getDefault()
    ): TinyAsrCatalog = withContext(Dispatchers.IO) {
        val cacheFile = File(File(context.filesDir, CACHE_DIR), CACHE_FILE)
        var json: String? = null
        val cacheFresh = cacheFile.exists() &&
            System.currentTimeMillis() - cacheFile.lastModified() < CACHE_MAX_AGE_MS
        if (cacheFresh) {
            json = runCatching { cacheFile.readText() }.getOrNull()
        }
        if (json == null) {
            val fetched = runCatching { fetchCatalog() }
                .onFailure { AppLogger.w(TAG, "Catalog fetch failed: ${it.message}") }
                .getOrNull()
            if (fetched != null) {
                json = fetched
                runCatching {
                    cacheFile.parentFile?.mkdirs()
                    cacheFile.writeText(fetched)
                }.onFailure { AppLogger.w(TAG, "Failed to cache catalog: ${it.message}") }
            } else if (cacheFile.exists()) {
                json = runCatching { cacheFile.readText() }.getOrNull()
            }
        }
        if (json != null) {
            runCatching { TinyAsrCatalogParser.parse(json, libVersion, locale) }
                .onFailure { AppLogger.w(TAG, "Failed to parse catalog: ${it.message}") }
                .getOrNull()?.let { return@withContext it }
        }
        loadBundled(context, libVersion, locale)
    }

    private fun fetchCatalog(): String? {
        var currentUrl = CATALOG_URL
        var redirects = 0
        var connection: HttpURLConnection? = null
        while (redirects < 5) {
            connection = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 15_000
                instanceFollowRedirects = true
            }
            val status = connection.responseCode
            if (status == HttpURLConnection.HTTP_MOVED_TEMP ||
                status == HttpURLConnection.HTTP_MOVED_PERM ||
                status == 307 || status == 308
            ) {
                currentUrl = connection.getHeaderField("Location") ?: return null
                redirects++
            } else {
                break
            }
        }
        val conn = connection ?: return null
        if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
        val text = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        return text.takeIf { it.trimStart().startsWith("[") }
    }
}
