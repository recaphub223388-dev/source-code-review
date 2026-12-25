package com.recapflow.mm.pipeline

data class TranscriptLine(val index: Int, val startMs: Long, val endMs: Long, val text: String, val speaker: String? = null)
data class BurmeseScriptLine(val index: Int, val startMs: Long, val endMs: Long, val sourceText: String, val burmeseText: String, val speaker: String? = null, val voiceId: String? = null)
class ProviderException(message: String, cause: Throwable? = null) : Exception(message, cause)
