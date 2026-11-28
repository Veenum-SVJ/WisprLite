package com.edib.openwhispr

data class TranscriptionFailure(
    val category: Category,
    val retryAutomatically: Boolean,
    val userMessage: String,
) {
    enum class Category { NETWORK, TRANSIENT_PROVIDER, CONFIGURATION, INVALID_RESPONSE }

    companion object {
        fun network() = TranscriptionFailure(Category.NETWORK, true, "Unable to reach transcription provider")
        fun forHttp(code: Int): TranscriptionFailure = when (code) {
            408, 425, 429, in 500..599 -> TranscriptionFailure(
                Category.TRANSIENT_PROVIDER, true, "Transcription service is temporarily unavailable (HTTP $code)")
            else -> TranscriptionFailure(
                Category.CONFIGURATION, false, "Check your transcription provider settings (HTTP $code)")
        }
        fun configuration(message: String = "Check your transcription URL, model, and API key") =
            TranscriptionFailure(Category.CONFIGURATION, false, message)
        fun invalidResponse() = TranscriptionFailure(
            Category.INVALID_RESPONSE, false, "Transcription provider returned an invalid response")
    }
}
