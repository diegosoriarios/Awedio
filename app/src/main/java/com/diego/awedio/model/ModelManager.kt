package com.diego.awedio.model

import android.content.Context
import com.diego.awedio.tinyasr.TinyAsrLib
import com.diego.awedio.util.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

object ModelManager {
    private const val TAG = "ModelManager"

    private const val SIZE_TOLERANCE = 0.98f
    private const val TINYASR_DIR_NAME = "tinyasr"
    private const val VAD_FILE_NAME = "silero_vad.onnx"
    private const val LID_FILE_NAME = "tinylid.bin"
    private const val PARA_FILE_NAME = "tinypar.tpar"
    private const val TINYASR_META_PREFIX = "tinyasr_meta_"

    private val tinyAsrLib by lazy { TinyAsrLib() }

    fun tinyAsrDir(context: Context): File {
        val modelsDir = File(context.filesDir, "models")
        val dir = File(modelsDir, TINYASR_DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun vadFile(context: Context): File = File(tinyAsrDir(context), VAD_FILE_NAME)
    fun lidFile(context: Context): File = File(tinyAsrDir(context), LID_FILE_NAME)
    fun paraFile(context: Context): File = File(tinyAsrDir(context), PARA_FILE_NAME)

    fun getModelFile(context: Context, model: SpeechModelDef): File = when (model) {
        is WhisperModelDef -> {
            val modelsDir = File(context.filesDir, "models")
            if (!modelsDir.exists()) modelsDir.mkdirs()
            File(modelsDir, model.fileName)
        }
        is TinyAsrModelDef -> File(tinyAsrDir(context), model.fileName)
        else -> error("Unsupported model type: ${model.id}")
    }

    fun isModelDownloaded(context: Context, model: SpeechModelDef): Boolean = when (model) {
        is WhisperModelDef -> {
            val file = getModelFile(context, model)
            val minBytes = (model.sizeBytes * SIZE_TOLERANCE).toLong()
            val exists = file.exists() && file.length() >= minBytes
            AppLogger.i(TAG, "isModelDownloaded check [${model.id}]: $exists (${file.length()} bytes, expected >= $minBytes at ${file.absolutePath})")
            exists
        }
        is TinyAsrModelDef -> isTinyAsrDownloaded(context, model)
        else -> false
    }

    private fun isTinyAsrDownloaded(context: Context, model: TinyAsrModelDef): Boolean {
        val speechFile = getModelFile(context, model)
        val vad = vadFile(context)
        if (!speechFile.exists() || speechFile.length() <= 0L) return false
        if (!vad.exists() || vad.length() <= 0L) return false
        val meta = prefs(context).getString(metaKey(model), null) ?: return false
        val savedVersion = meta.substringBefore('|').toIntOrNull() ?: return false
        val resolvedUrl = meta.substringAfter('|', "")
        if (resolvedUrl.isNotEmpty() && resolvedUrl != model.url) return false
        val libVersion = currentLibVersion()
        val valid = savedVersion <= libVersion
        AppLogger.i(TAG, "isModelDownloaded check [${model.id}]: $valid (savedVersion=$savedVersion, libVersion=$libVersion)")
        return valid
    }

    private fun currentLibVersion(): Int =
        runCatching { tinyAsrLib.version() }
            .onFailure { AppLogger.w(TAG, "Could not read tinyasr version: ${it.message}") }
            .getOrDefault(10)

    fun getDownloadStatusMap(context: Context, models: List<SpeechModelDef>): Map<String, Boolean> =
        models.associate { it.id to isModelDownloaded(context, it) }

    fun deleteModel(context: Context, model: SpeechModelDef): Boolean {
        val file = getModelFile(context, model)
        val deleted = if (file.exists() && file.delete()) {
            AppLogger.i(TAG, "Model [$model.id] deleted from ${file.absolutePath}")
            true
        } else {
            AppLogger.e(TAG, "Failed to delete model [$model.id] at ${file.absolutePath}")
            false
        }
        if (model is TinyAsrModelDef) {
            prefs(context).edit().remove(metaKey(model)).apply()
        }
        return deleted
    }

    suspend fun downloadModel(
        context: Context,
        model: SpeechModelDef,
        tinyAsrHelpers: TinyAsrHelpers?,
        onProgress: (Float) -> Unit,
        onResult: (Boolean, String?) -> Unit
    ) = withContext(Dispatchers.IO) {
        when (model) {
            is WhisperModelDef -> downloadWhisperModel(context, model, onProgress, onResult)
            is TinyAsrModelDef -> downloadTinyAsrModel(context, model, tinyAsrHelpers, onProgress, onResult)
            else -> withContext(Dispatchers.Main) {
                onResult(false, "Unsupported model type")
            }
        }
    }

    private suspend fun downloadWhisperModel(
        context: Context,
        model: WhisperModelDef,
        onProgress: (Float) -> Unit,
        onResult: (Boolean, String?) -> Unit
    ) {
        val targetFile = getModelFile(context, model)
        val tempFile = File(targetFile.parentFile, "${model.fileName}.tmp")

        try {
            AppLogger.i(TAG, "Starting download of [${model.id}] from ${model.url}")
            var currentUrl = model.url
            var connection: HttpURLConnection? = null
            var redirects = 0

            while (redirects < 5) {
                val url = URL(currentUrl)
                connection = url.openConnection() as HttpURLConnection
                connection.connectTimeout = 15000
                connection.readTimeout = 30000
                connection.instanceFollowRedirects = true

                val status = connection.responseCode
                if (status == HttpURLConnection.HTTP_MOVED_TEMP ||
                    status == HttpURLConnection.HTTP_MOVED_PERM ||
                    status == 307 || status == 308
                ) {
                    currentUrl = connection.getHeaderField("Location")
                    redirects++
                } else {
                    break
                }
            }

            if (connection == null || connection.responseCode != HttpURLConnection.HTTP_OK) {
                val responseMsg = connection?.responseMessage ?: "Unknown error"
                AppLogger.e(TAG, "HTTP error during model download: ${connection?.responseCode} - $responseMsg")
                withContext(Dispatchers.Main) {
                    onResult(false, "HTTP ${connection?.responseCode}: $responseMsg")
                }
                return
            }

            val contentLength = connection.contentLengthLong
            AppLogger.i(TAG, "Downloading [${model.id}]. Expected size: $contentLength bytes")

            connection.inputStream.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(32 * 1024)
                    var bytesRead: Int
                    var totalDownloaded: Long = 0

                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        output.write(buffer, 0, bytesRead)
                        totalDownloaded += bytesRead

                        if (contentLength > 0) {
                            val progress = totalDownloaded.toFloat() / contentLength.toFloat()
                            onProgress(progress.coerceIn(0f, 1f))
                        }
                    }
                }
            }

            val minBytes = (model.sizeBytes * SIZE_TOLERANCE).toLong()
            if (tempFile.exists() && tempFile.length() >= minBytes) {
                if (targetFile.exists()) targetFile.delete()
                tempFile.renameTo(targetFile)
                AppLogger.i(TAG, "Model [${model.id}] downloaded successfully to ${targetFile.absolutePath}")
                withContext(Dispatchers.Main) {
                    onProgress(1.0f)
                    onResult(true, null)
                }
            } else {
                AppLogger.e(TAG, "Downloaded file incomplete (${tempFile.length()} bytes, expected >= $minBytes)")
                tempFile.delete()
                withContext(Dispatchers.Main) {
                    onResult(false, "Downloaded file incomplete (${tempFile.length()} bytes).")
                }
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error downloading model: ${e.message}", e)
            if (tempFile.exists()) tempFile.delete()
            withContext(Dispatchers.Main) {
                onResult(false, e.message ?: "Network error downloading model")
            }
        }
    }

    private data class DownloadStep(
        val url: String,
        val target: File,
        val required: Boolean,
        val weight: Float,
        val isSpeechModel: Boolean = false
    )

    private suspend fun downloadTinyAsrModel(
        context: Context,
        model: TinyAsrModelDef,
        helpers: TinyAsrHelpers?,
        onProgress: (Float) -> Unit,
        onResult: (Boolean, String?) -> Unit
    ) {
        try {
            if (helpers == null || helpers.vad == null) {
                withContext(Dispatchers.Main) {
                    onResult(false, "TinyASR model catalog is unavailable")
                }
                return
            }

            AppLogger.i(TAG, "Starting TinyASR download of [${model.id}] from ${model.url}")
            val steps = mutableListOf<DownloadStep>()
            steps += DownloadStep(helpers.vad.url, vadFile(context), required = true, weight = 0.05f)
            helpers.lid?.let {
                steps += DownloadStep(it.url, lidFile(context), required = false, weight = 0.10f)
            }
            helpers.para?.let {
                steps += DownloadStep(it.url, paraFile(context), required = false, weight = 0.03f)
            }
            steps += DownloadStep(
                url = model.url,
                target = getModelFile(context, model),
                required = true,
                weight = 0.82f,
                isSpeechModel = true
            )

            var completedWeight = 0f
            for (step in steps) {
                val alreadyPresent = if (step.isSpeechModel) {
                    isTinyAsrDownloaded(context, model)
                } else {
                    step.target.exists() && step.target.length() > 0L
                }
                if (alreadyPresent) {
                    completedWeight += step.weight
                    onProgress(completedWeight.coerceAtMost(1f))
                    continue
                }
                val baseWeight = completedWeight
                val error = downloadGzipFile(step.url, step.target) { fraction ->
                    onProgress((baseWeight + step.weight * fraction).coerceIn(0f, 1f))
                }
                if (error != null) {
                    if (step.required) {
                        AppLogger.e(TAG, "TinyASR download failed for ${step.target.name}: $error")
                        withContext(Dispatchers.Main) {
                            onResult(false, error)
                        }
                        return
                    } else {
                        AppLogger.w(TAG, "Optional TinyASR file ${step.target.name} failed: $error")
                    }
                } else if (step.isSpeechModel) {
                    saveTinyAsrMeta(context, model)
                }
                completedWeight += step.weight
                onProgress(completedWeight.coerceAtMost(1f))
            }

            AppLogger.i(TAG, "TinyASR model [${model.id}] downloaded successfully")
            withContext(Dispatchers.Main) {
                onProgress(1.0f)
                onResult(true, null)
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error downloading TinyASR model: ${e.message}", e)
            withContext(Dispatchers.Main) {
                onResult(false, e.message ?: "Network error downloading model")
            }
        }
    }

    private fun downloadGzipFile(
        url: String,
        targetFile: File,
        onProgress: (Float) -> Unit
    ): String? {
        val tempFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
        targetFile.parentFile?.mkdirs()
        try {
            var currentUrl = url
            var redirects = 0
            var connection: HttpURLConnection? = null
            while (redirects < 5) {
                connection = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 30000
                    instanceFollowRedirects = true
                }
                val status = connection.responseCode
                if (status == HttpURLConnection.HTTP_MOVED_TEMP ||
                    status == HttpURLConnection.HTTP_MOVED_PERM ||
                    status == 307 || status == 308
                ) {
                    currentUrl = connection.getHeaderField("Location")
                        ?: return "Redirect without Location header"
                    redirects++
                } else {
                    break
                }
            }

            val conn = connection ?: return "Connection failed"
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                val responseMsg = conn.responseMessage ?: "Unknown error"
                AppLogger.e(TAG, "HTTP error during TinyASR download: ${conn.responseCode} - $responseMsg")
                return "HTTP ${conn.responseCode}: $responseMsg"
            }

            val contentLength = conn.contentLengthLong
            var countedBytes = 0L
            conn.inputStream.use { raw ->
                val counting = object : FilterInputStream(raw) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val read = super.read(b, off, len)
                        if (read > 0) countedBytes += read
                        return read
                    }

                    override fun read(): Int {
                        val value = super.read()
                        if (value >= 0) countedBytes++
                        return value
                    }
                }
                GZIPInputStream(counting).use { gzip ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var read: Int
                        while (gzip.read(buffer).also { read = it } != -1) {
                            output.write(buffer, 0, read)
                            if (contentLength > 0) {
                                onProgress((countedBytes.toFloat() / contentLength.toFloat()).coerceIn(0f, 1f))
                            }
                        }
                    }
                }
            }

            if (!tempFile.exists() || tempFile.length() <= 0L) {
                tempFile.delete()
                return "Downloaded file is empty"
            }
            if (targetFile.exists()) targetFile.delete()
            if (!tempFile.renameTo(targetFile)) {
                tempFile.delete()
                return "Could not move downloaded file into place"
            }
            return null
        } catch (e: Exception) {
            tempFile.delete()
            return e.message ?: "Network error downloading model"
        }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(WhisperModels.PREFS_NAME, Context.MODE_PRIVATE)

    private fun metaKey(model: TinyAsrModelDef): String =
        "$TINYASR_META_PREFIX${model.id}"

    private fun saveTinyAsrMeta(context: Context, model: TinyAsrModelDef) {
        prefs(context).edit()
            .putString(metaKey(model), "${model.version}|${model.url}")
            .apply()
    }
}
