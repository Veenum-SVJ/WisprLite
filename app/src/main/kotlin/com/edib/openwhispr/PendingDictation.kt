package com.edib.openwhispr

enum class PendingState { PENDING, RETRYING, FAILED }

data class PendingDictation(
    val id: String,
    val createdAt: Long,
    val speakingMillis: Long,
    val audioName: String,
    val cleanupRequested: Boolean,
    val languageProfile: String,
    val tone: Tone,
    val state: PendingState,
    val failureCategory: TranscriptionFailure.Category?,
    val failureMessage: String?,
    val attempts: Int,
    val lastAttemptAt: Long,
    val claimToken: String?,
    val claimExpiresAt: Long,
)

object PendingDictationPolicy {
    const val RETENTION_DAYS = 7L
    const val CLAIM_LEASE_MILLIS = 4 * 60 * 1000L
    fun expired(createdAt: Long, now: Long): Boolean = now - createdAt >= RETENTION_DAYS * RetentionPolicy.DAY_MILLIS
    fun canClaim(state: PendingState, claimExpiresAt: Long, now: Long): Boolean =
        state != PendingState.RETRYING || claimExpiresAt <= now
}
