package com.diego.awedio.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.diego.awedio.R
import com.diego.awedio.audio.AudioConverter
import com.diego.awedio.data.AppDatabase
import com.diego.awedio.data.TranscriptionEntity
import com.diego.awedio.model.LanguageNames
import com.diego.awedio.model.ModelManager
import com.diego.awedio.model.SpeechModelDef
import com.diego.awedio.model.TinyAsrCatalog
import com.diego.awedio.model.TinyAsrCatalogRepository
import com.diego.awedio.model.TinyAsrModelDef
import com.diego.awedio.model.TranscriptionLanguage
import com.diego.awedio.model.WhisperModelDef
import com.diego.awedio.model.WhisperModels
import com.diego.awedio.tinyasr.TinyAsrLib
import com.diego.awedio.util.AppLogger
import com.diego.awedio.whisper.WhisperLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val db by lazy { AppDatabase.getDatabase(getApplication()) }
    private val dao by lazy { db.transcriptionDao() }
    private val whisperLib by lazy { WhisperLib() }
    private val tinyAsrLib by lazy { TinyAsrLib() }
    private val prefs by lazy {
        getApplication<Application>().getSharedPreferences(WhisperModels.PREFS_NAME, android.content.Context.MODE_PRIVATE)
    }

    private val _transcriptionsList = MutableStateFlow<List<TranscriptionEntity>>(emptyList())
    val transcriptions: StateFlow<List<TranscriptionEntity>> = _transcriptionsList.asStateFlow()

    private val _selectedTranscription = MutableStateFlow<TranscriptionEntity?>(null)
    val selectedTranscription: StateFlow<TranscriptionEntity?> = _selectedTranscription.asStateFlow()

    private val _selectedModel = MutableStateFlow<SpeechModelDef>(WhisperModels.DEFAULT)
    val selectedModel: StateFlow<SpeechModelDef> = _selectedModel.asStateFlow()

    private val _availableModels = MutableStateFlow<List<SpeechModelDef>>(WhisperModels.ALL)
    val availableModels: StateFlow<List<SpeechModelDef>> = _availableModels.asStateFlow()

    private val _tinyAsrCatalog = MutableStateFlow<TinyAsrCatalog?>(null)

    private val _availableLanguages = MutableStateFlow<List<TranscriptionLanguage>>(emptyList())
    val availableLanguages: StateFlow<List<TranscriptionLanguage>> = _availableLanguages.asStateFlow()

    private val _modelDownloadStatus = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val modelDownloadStatus: StateFlow<Map<String, Boolean>> = _modelDownloadStatus.asStateFlow()

    private val _isModelDownloaded = MutableStateFlow(false)
    val isModelDownloaded: StateFlow<Boolean> = _isModelDownloaded.asStateFlow()

    private val _isDownloadingModel = MutableStateFlow(false)
    val isDownloadingModel: StateFlow<Boolean> = _isDownloadingModel.asStateFlow()

    private val _downloadProgress = MutableStateFlow(0f)
    val downloadProgress: StateFlow<Float> = _downloadProgress.asStateFlow()

    private val _isTranscribing = MutableStateFlow(false)
    val isTranscribing: StateFlow<Boolean> = _isTranscribing.asStateFlow()

    private val _statusMessage = MutableStateFlow<UiMessage?>(null)
    val statusMessage: StateFlow<UiMessage?> = _statusMessage.asStateFlow()

    private val _showModelMissingDialog = MutableStateFlow(false)
    val showModelMissingDialog: StateFlow<Boolean> = _showModelMissingDialog.asStateFlow()

    private val _transcriptionLanguage = MutableStateFlow(TranscriptionLanguage.DEVICE)
    val transcriptionLanguage: StateFlow<TranscriptionLanguage> = _transcriptionLanguage.asStateFlow()

    private var pendingAudioUri: Uri? = null

    init {
        AppLogger.i(TAG, "MainViewModel initialized.")
        val app = getApplication<Application>()
        val libVersion = runCatching { tinyAsrLib.version() }
            .onFailure { AppLogger.w(TAG, "tinyasr version unavailable, using fallback: ${it.message}") }
            .getOrDefault(10)
        val bundledCatalog = TinyAsrCatalogRepository.loadBundled(app, libVersion)
        _tinyAsrCatalog.value = bundledCatalog
        refreshAvailableLanguages()
        restoreTranscriptionLanguage()
        restoreSelectedModel()
        refreshAvailableModels()
        refreshModelStatus()
        refreshTranscriptions()

        viewModelScope.launch {
            val refreshed = TinyAsrCatalogRepository.refresh(app, libVersion)
            withContext(Dispatchers.Main) { onCatalogUpdated(refreshed) }
        }
    }

    private fun refreshAvailableLanguages() {
        val catalog = _tinyAsrCatalog.value
        val normalizedSeen = linkedSetOf<String>()
        val languageCodes = mutableListOf<String>()
        fun addCode(code: String) {
            val normalized = LanguageNames.normalize(code)
            if (normalizedSeen.add(normalized)) languageCodes += code
        }
        listOf("en", "pt", "es").forEach { preferred ->
            val match = catalog?.languageCodes?.firstOrNull {
                LanguageNames.normalize(it) == preferred
            } ?: preferred
            addCode(match)
        }
        catalog?.languageCodes?.forEach { addCode(it) }

        val commonCodes = listOf("en", "pt", "es")
        val common = commonCodes.mapNotNull { preferred ->
            languageCodes.firstOrNull { LanguageNames.normalize(it) == preferred }
        }
        val rest = languageCodes
            .filter { code -> LanguageNames.normalize(code) !in commonCodes }
            .sortedBy { LanguageNames.displayName(it).lowercase(Locale.getDefault()) }
        _availableLanguages.value =
            listOf(TranscriptionLanguage.DEVICE, TranscriptionLanguage.AUTO) +
                (common + rest).map { TranscriptionLanguage.explicit(it) }
    }

    private fun refreshTranscriptions() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                AppLogger.i(TAG, "Executing query to fetch transcriptions from Room...")
                val list = dao.transcriptionsList
                val count = list?.size ?: 0
                AppLogger.i(TAG, "Fetched $count transcription(s) from Room database.")
                _transcriptionsList.value = list ?: emptyList()
            } catch (e: Exception) {
                AppLogger.e(TAG, "Error fetching transcriptions list from Room: ${e.message}", e)
            }
        }
    }

    private fun restoreSelectedModel() {
        try {
            val savedId = prefs.getString(WhisperModels.PREF_SELECTED_MODEL_ID, WhisperModels.DEFAULT.id)
            val catalog = _tinyAsrCatalog.value
            if (savedId?.startsWith(TINYASR_ID_PREFIX) == true) {
                val savedTiny = catalog?.modelById(savedId)
                val fallbackTiny = catalog?.modelForLanguage(currentLanguageCode())
                val tiny = savedTiny ?: fallbackTiny
                if (tiny != null) {
                    _selectedModel.value = tiny
                    AppLogger.i(TAG, "Restored selected TinyASR model from prefs: ${tiny.id}")
                    return
                }
            }
            val model = WhisperModels.byId(savedId)
            _selectedModel.value = model
            AppLogger.i(TAG, "Restored selected model from prefs: ${model.id}")
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error restoring selected model: ${e.message}", e)
        }
    }

    private fun restoreTranscriptionLanguage() {
        val saved = prefs.getString(TranscriptionLanguage.PREF_KEY, null)
        val availableCodes = _availableLanguages.value
            .filter { !it.isAuto && !it.isDevice }
            .mapNotNull { it.code }
            .toSet()
        _transcriptionLanguage.value = TranscriptionLanguage.fromPref(saved, availableCodes)
        AppLogger.i(TAG, "Restored transcription language: ${_transcriptionLanguage.value.prefValue}")
    }

    private fun currentLanguageCode(): String? {
        val language = _transcriptionLanguage.value
        val catalog = _tinyAsrCatalog.value
        return when {
            language.isAuto -> null
            language.isDevice -> TranscriptionLanguage.resolveDeviceCode(catalog)
            else -> language.code
        }
    }

    private fun refreshAvailableModels() {
        val catalog = _tinyAsrCatalog.value
        val language = _transcriptionLanguage.value
        val tinyModels: List<SpeechModelDef> = when {
            language.isAuto -> catalog?.models.orEmpty()
            language.isDevice -> {
                val code = TranscriptionLanguage.resolveDeviceCode(catalog)
                if (code != null) {
                    catalog?.modelForLanguage(code)?.let { listOf(it) } ?: emptyList()
                } else {
                    catalog?.models.orEmpty()
                }
            }
            else -> catalog?.modelForLanguage(language.code)?.let { listOf(it) } ?: emptyList()
        }
        _availableModels.value = tinyModels + WhisperModels.ALL
    }

    private fun onCatalogUpdated(catalog: TinyAsrCatalog) {
        _tinyAsrCatalog.value = catalog
        refreshAvailableLanguages()

        val availableCodes = _availableLanguages.value
            .filter { !it.isAuto && !it.isDevice }
            .mapNotNull { it.code }
            .toSet()
        val current = _transcriptionLanguage.value
        if (!current.isAuto && !current.isDevice && current.code !in availableCodes) {
            val fallback = TranscriptionLanguage.fromPref(current.prefValue, availableCodes)
            _transcriptionLanguage.value = fallback
        }

        val selected = _selectedModel.value
        if (selected is TinyAsrModelDef) {
            val updated = catalog.modelById(selected.id)
            if (updated != null) {
                _selectedModel.value = updated
            } else {
                val replacement = catalog.modelForLanguage(currentLanguageCode())
                    ?: catalog.models.firstOrNull()
                if (replacement != null) {
                    _selectedModel.value = replacement
                    prefs.edit().putString(WhisperModels.PREF_SELECTED_MODEL_ID, replacement.id).apply()
                }
            }
        }
        refreshAvailableModels()
        refreshModelStatus()
    }

    fun setTranscriptionLanguage(language: TranscriptionLanguage) {
        if (_isDownloadingModel.value) {
            AppLogger.w(TAG, "Cannot switch language while downloading.")
            _statusMessage.value = UiMessage(R.string.msg_wait_download)
            return
        }
        _transcriptionLanguage.value = language
        prefs.edit().putString(TranscriptionLanguage.PREF_KEY, language.prefValue).apply()
        AppLogger.i(TAG, "Transcription language set to: ${language.prefValue}")

        val selected = _selectedModel.value
        if (selected is TinyAsrModelDef) {
            val catalog = _tinyAsrCatalog.value
            val code = when {
                language.isAuto -> null
                language.isDevice -> TranscriptionLanguage.resolveDeviceCode(catalog)
                else -> language.code
            }
            val replacement = code?.let { catalog?.modelForLanguage(it) }
            if (replacement != null && replacement.id != selected.id) {
                _selectedModel.value = replacement
                prefs.edit().putString(WhisperModels.PREF_SELECTED_MODEL_ID, replacement.id).apply()
                AppLogger.i(TAG, "Switched TinyASR model to ${replacement.id} for language ${language.prefValue}")
            }
        }
        refreshAvailableModels()
        refreshModelStatus()
    }

    private fun refreshModelStatus() {
        try {
            val models = (WhisperModels.ALL + (_tinyAsrCatalog.value?.models ?: emptyList()))
                .distinctBy { it.id }
            val statusMap = ModelManager.getDownloadStatusMap(getApplication(), models)
            _modelDownloadStatus.value = statusMap
            _isModelDownloaded.value = statusMap[_selectedModel.value.id] == true
            AppLogger.i(TAG, "Model status refreshed: $statusMap (selected=${_selectedModel.value.id})")
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error refreshing model status: ${e.message}", e)
        }
    }

    fun selectModel(model: SpeechModelDef) {
        if (_isDownloadingModel.value) {
            AppLogger.w(TAG, "Cannot switch model while downloading.")
            _statusMessage.value = UiMessage(R.string.msg_wait_download)
            return
        }

        val isDownloaded = _modelDownloadStatus.value[model.id] == true
        _selectedModel.value = model
        _isModelDownloaded.value = isDownloaded

        try {
            prefs.edit().putString(WhisperModels.PREF_SELECTED_MODEL_ID, model.id).apply()
            AppLogger.i(TAG, "Selected model persisted: ${model.id}")
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error persisting selected model: ${e.message}", e)
        }

        _statusMessage.value = if (isDownloaded) {
            UiMessage(R.string.msg_model_selected, listOf(model.displayName))
        } else {
            UiMessage(R.string.msg_model_selected_download, listOf(model.displayName, model.sizeLabel))
        }
    }

    fun checkModelStatus() {
        refreshModelStatus()
    }

    fun downloadModel() {
        if (_isDownloadingModel.value) return

        val model = _selectedModel.value
        val helpers = _tinyAsrCatalog.value?.helpers

        viewModelScope.launch {
            _isDownloadingModel.value = true
            _downloadProgress.value = 0f
            _statusMessage.value = UiMessage(R.string.msg_downloading, listOf(model.displayName, model.sizeLabel))
            AppLogger.i(TAG, "User triggered model download for [${model.id}].")

            ModelManager.downloadModel(
                context = getApplication(),
                model = model,
                tinyAsrHelpers = helpers,
                onProgress = { progress ->
                    _downloadProgress.value = progress
                },
                onResult = { success, error ->
                    _isDownloadingModel.value = false
                    if (success) {
                        refreshModelStatus()
                        _statusMessage.value = UiMessage(R.string.msg_model_installed, listOf(model.displayName))
                        _showModelMissingDialog.value = false
                        AppLogger.i(TAG, "Model [${model.id}] download completed successfully.")

                        pendingAudioUri?.let { uri ->
                            AppLogger.i(TAG, "Resuming pending audio transcription for Uri: $uri")
                            pendingAudioUri = null
                            processAudioUri(uri)
                        }
                    } else {
                        val appContext = getApplication<Application>()
                        val errorDetail = error ?: appContext.getString(R.string.unknown_error)
                        _statusMessage.value = UiMessage(R.string.msg_download_error, listOf(errorDetail))
                        AppLogger.e(TAG, "Download error: $errorDetail")
                    }
                }
            )
        }
    }

    fun deleteModel(model: SpeechModelDef) {
        if (_isDownloadingModel.value && _selectedModel.value.id == model.id) {
            AppLogger.w(TAG, "Cannot delete model [${model.id}] while downloading it.")
            return
        }

        if (_selectedModel.value.id == model.id) {
            _statusMessage.value = UiMessage(R.string.msg_cannot_delete_in_use)
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            val deleted = ModelManager.deleteModel(getApplication(), model)
            _statusMessage.value = if (deleted) {
                UiMessage(R.string.msg_model_deleted, listOf(model.displayName))
            } else {
                UiMessage(R.string.msg_model_delete_error, listOf(model.displayName))
            }
            withContext(Dispatchers.Main) { refreshModelStatus() }
        }
    }

    fun handleSharedAudioUri(uri: Uri) {
        AppLogger.i(TAG, "handleSharedAudioUri called for Uri: $uri")
        if (!_isModelDownloaded.value) {
            val model = _selectedModel.value
            AppLogger.w(TAG, "Model [${model.id}] not downloaded. Prompting user to download.")
            pendingAudioUri = uri
            _showModelMissingDialog.value = true
            _statusMessage.value = UiMessage(R.string.msg_download_to_transcribe, listOf(model.displayName, model.sizeLabel))
            return
        }
        processAudioUri(uri)
    }

    private fun processAudioUri(uri: Uri) {
        val model = _selectedModel.value
        val appContext = getApplication<Application>()

        val language = _transcriptionLanguage.value
        val deviceLanguage = Locale.getDefault().language
        val whisperLanguage = TranscriptionLanguage.whisperCode(language, deviceLanguage)
        val languageLabel = language.label(appContext)

        viewModelScope.launch(Dispatchers.IO) {
            _isTranscribing.value = true
            _statusMessage.value = UiMessage(R.string.msg_accessing_audio)
            AppLogger.i(TAG, "Starting audio processing pipeline for Uri: $uri (model=${model.id}, lang=${language.prefValue})")

            val copiedFile = AudioConverter.copyUriToCache(appContext, uri)
            if (copiedFile == null) {
                _isTranscribing.value = false
                _statusMessage.value = UiMessage(R.string.err_access_audio)
                AppLogger.e(TAG, "Failed to copy shared Uri stream to cache file.")
                return@launch
            }

            _statusMessage.value = UiMessage(R.string.msg_converting)
            val wavFile = AudioConverter.convertTo16kHzWav(appContext, copiedFile)
            if (wavFile == null || !wavFile.exists()) {
                _isTranscribing.value = false
                _statusMessage.value = UiMessage(R.string.err_conversion)
                AppLogger.e(TAG, "FFmpeg conversion produced null or empty file.")
                return@launch
            }

            _statusMessage.value = UiMessage(R.string.msg_transcribing, listOf(model.displayName, languageLabel))
            val transcribedText = withContext(Dispatchers.IO) {
                try {
                    val samples = WhisperLib.readWavSamples(wavFile)
                    if (samples.isEmpty()) {
                        AppLogger.e(TAG, "Audio sample buffer was empty after reading WAV")
                        return@withContext appContext.getString(R.string.err_no_samples)
                    }
                    when (model) {
                        is WhisperModelDef -> transcribeWithWhisper(
                            appContext,
                            model,
                            samples,
                            whisperLanguage
                        )
                        is TinyAsrModelDef -> transcribeWithTinyAsr(
                            appContext,
                            model,
                            language,
                            samples
                        )
                        else -> appContext.getString(R.string.err_model_init)
                    }
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Transcription error: ${e.message}", e)
                    appContext.getString(R.string.err_transcription, e.message ?: "")
                }
            }

            _isTranscribing.value = false

            val textToSave = if (transcribedText.isBlank()) {
                appContext.getString(R.string.msg_no_speech)
            } else {
                transcribedText
            }

            val durationSeconds = (wavFile.length() - 44) / (16000 * 2)
            val entity = TranscriptionEntity(
                timestamp = System.currentTimeMillis(),
                transcribedText = textToSave,
                audioFilename = copiedFile.name,
                durationSeconds = if (durationSeconds > 0) durationSeconds.toInt() else null
            )

            try {
                AppLogger.i(TAG, "Inserting transcription entity into Room database...")
                val id = dao.insertTranscription(entity)
                val newEntity = entity.copy(id = id)
                AppLogger.i(TAG, "Successfully inserted entity into Room with generated ID: $id")
                _selectedTranscription.value = newEntity
                _statusMessage.value = UiMessage(R.string.msg_transcription_complete)
                refreshTranscriptions()
            } catch (e: Exception) {
                AppLogger.e(TAG, "Error saving transcription to Room: ${e.message}", e)
                _statusMessage.value = UiMessage(R.string.err_save, listOf(e.message ?: ""))
            }
        }
    }

    private fun transcribeWithWhisper(
        context: Application,
        model: WhisperModelDef,
        samples: FloatArray,
        languageCode: String
    ): String {
        val modelFile = ModelManager.getModelFile(context, model)
        AppLogger.i(TAG, "Initializing Whisper JNI context with model: ${modelFile.absolutePath}")
        val ctxPtr = whisperLib.initContext(modelFile.absolutePath)
        if (ctxPtr == 0L) {
            AppLogger.e(TAG, "Failed to init whisper context (returned 0)")
            return context.getString(R.string.err_model_init)
        }
        try {
            AppLogger.i(TAG, "Calling whisperLib.transcribeBuffer for ${samples.size} samples (language=$languageCode)...")
            val result = whisperLib.transcribeBuffer(ctxPtr, samples, languageCode)
            AppLogger.i(TAG, "Whisper transcription returned text length: ${result.length}")
            return result
        } finally {
            whisperLib.freeContext(ctxPtr)
        }
    }

    private fun transcribeWithTinyAsr(
        context: Application,
        model: TinyAsrModelDef,
        language: TranscriptionLanguage,
        samples: FloatArray
    ): String {
        val modelFile = ModelManager.getModelFile(context, model)
        val vadFile = ModelManager.vadFile(context)
        if (!modelFile.exists() || !vadFile.exists()) {
            AppLogger.e(TAG, "TinyASR model or VAD file is missing for [${model.id}]")
            return context.getString(R.string.err_model_init)
        }

        val catalog = _tinyAsrCatalog.value
        val explicitCode = when {
            language.isAuto -> null
            language.isDevice -> TranscriptionLanguage.resolveDeviceCode(catalog)
            else -> language.code
        }
        var languageCode = explicitCode?.let { code ->
            model.languages.firstOrNull { LanguageNames.normalize(it) == LanguageNames.normalize(code) }
        }
        if (languageCode == null && (language.isAuto || language.isDevice)) {
            val detected = detectTinyAsrLanguage(context, model, samples)
            languageCode = detected?.let { code ->
                model.languages.firstOrNull { LanguageNames.normalize(it) == LanguageNames.normalize(code) }
            }
        }
        if (languageCode == null) {
            languageCode = model.languages.firstOrNull()
        }
        if (languageCode == null) {
            AppLogger.e(TAG, "TinyASR model has no usable language for language=${language.prefValue}")
            return context.getString(R.string.err_model_init)
        }

        val paraFile = ModelManager.paraFile(context).takeIf { it.exists() && it.length() > 0L }
        AppLogger.i(
            TAG,
            "Transcribing with TinyASR: model=${modelFile.absolutePath}, lang=$languageCode, " +
                "samples=${samples.size}, para=${paraFile?.name ?: "none"}"
        )
        val startedAt = System.currentTimeMillis()
        val chunks = tinyAsrLib.transcribeFile(
            modelFile.absolutePath,
            vadFile.absolutePath,
            paraFile?.absolutePath,
            languageCode,
            samples
        )
        val elapsed = System.currentTimeMillis() - startedAt
        val result = TinyAsrLib.joinTranscriptionChunks(chunks)
        AppLogger.i(
            TAG,
            "TinyASR transcription finished in ${elapsed}ms (text length=${result.length}, lang=$languageCode)"
        )
        return result
    }

    private fun detectTinyAsrLanguage(
        context: Application,
        model: TinyAsrModelDef,
        samples: FloatArray
    ): String? {
        val lidFile = ModelManager.lidFile(context)
        val vadFile = ModelManager.vadFile(context)
        if (!lidFile.exists() || !vadFile.exists() || model.languages.isEmpty()) {
            AppLogger.w(TAG, "tinylid not available; using fallback language for ${model.id}")
            return null
        }
        val candidates = model.languages.joinToString(",")
        val result = runCatching {
            tinyAsrLib.detectLanguage(
                lidFile.absolutePath,
                vadFile.absolutePath,
                candidates,
                samples
            )
        }.onFailure {
            AppLogger.w(TAG, "tinylid detection failed: ${it.message}")
        }.getOrNull() ?: return null
        val code = result.substringBefore('|')
        val probability = result.substringAfter('|', "").toFloatOrNull() ?: 0f
        AppLogger.i(TAG, "tinylid detected '$code' with probability $probability (candidates=$candidates)")
        return if (probability >= 0.4f) code else null
    }

    fun selectTranscription(entity: TranscriptionEntity?) {
        _selectedTranscription.value = entity
    }

    fun deleteTranscription(entity: TranscriptionEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                AppLogger.i(TAG, "Deleting transcription ID ${entity.id}...")
                dao.deleteTranscription(entity)
                if (_selectedTranscription.value?.id == entity.id) {
                    _selectedTranscription.value = null
                }
                refreshTranscriptions()
            } catch (e: Exception) {
                AppLogger.e(TAG, "Error deleting transcription: ${e.message}", e)
            }
        }
    }

    fun clearHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                AppLogger.i(TAG, "Clearing all transcription history from Room...")
                dao.clearAll()
                _selectedTranscription.value = null
                refreshTranscriptions()
            } catch (e: Exception) {
                AppLogger.e(TAG, "Error clearing history: ${e.message}", e)
            }
        }
    }

    fun dismissModelDialog() {
        _showModelMissingDialog.value = false
    }

    fun clearStatusMessage() {
        _statusMessage.value = null
    }

    companion object {
        private const val TAG = "MainViewModel"
        private const val TINYASR_ID_PREFIX = "tinyasr:"
    }
}
