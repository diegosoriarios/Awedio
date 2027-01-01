package com.diego.awedio.model

import androidx.annotation.StringRes

enum class AsrEngine {
    WHISPER,
    TINYASR
}

interface SpeechModelDef {
    val id: String
    val displayName: String
    val sizeLabel: String
    @get:StringRes
    val speedLabelRes: Int
    val minRamGb: Int
    val recommended: Boolean
    val engine: AsrEngine
    val languages: List<String>
}
