package com.diego.awedio.tinyasr

import com.diego.awedio.util.AppLogger
import org.json.JSONArray

class TinyAsrLib {

    external fun version(): Int

    external fun transcribeFile(
        modelPath: String,
        vadPath: String,
        paraPath: String?,
        language: String,
        samples: FloatArray
    ): ByteArray

    external fun detectLanguage(
        lidPath: String,
        vadPath: String,
        candidates: String,
        samples: FloatArray
    ): String?

    companion object {
        private const val TAG = "TinyAsrLib"

        init {
            try {
                System.loadLibrary("tinyasr-jni")
                AppLogger.i(TAG, "tinyasr-jni native library loaded successfully")
            } catch (e: UnsatisfiedLinkError) {
                AppLogger.e(TAG, "Failed to load tinyasr-jni native library: ${e.message}", e)
            }
        }

        fun joinTranscriptionChunks(chunks: ByteArray): String {
            val jsonStream = String(chunks, Charsets.UTF_8)
            val builder = StringBuilder()
            var hasWords = false
            for (line in jsonStream.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                val words = try {
                    JSONArray(trimmed)
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Failed to parse tinyasr output chunk: ${e.message}", e)
                    continue
                }
                for (i in 0 until words.length()) {
                    val word = words.optJSONObject(i) ?: continue
                    val text = word.optString("text", "")
                    if (text.isEmpty()) continue
                    val join = word.optBoolean("join", false)
                    if (hasWords && !join) builder.append(' ')
                    builder.append(text)
                    hasWords = true
                }
            }
            return builder.toString().trim()
        }
    }
}
