package com.edib.openwhispr

import android.content.Context
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PendingDictationCoordinator(private val context: Context) {
    enum class Trigger { IMMEDIATE, AUTOMATIC, MANUAL }
    sealed class Outcome {
        data class Success(val text: String) : Outcome()
        data class Failed(val failure: TranscriptionFailure) : Outcome()
        data object AlreadyClaimedOrDeleted : Outcome()
    }

    fun retry(id: String, trigger: Trigger): Outcome {
        val token = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        PendingDictationRepository(context).use { repo ->
            val pending = repo.claim(id, token, now, now + PendingDictationPolicy.CLAIM_LEASE_MILLIS)
                ?: return Outcome.AlreadyClaimedOrDeleted
            val selection = try { ProviderProfiles(context).speechSelection() } catch (_: Exception) {
                return fail(repo, pending, token, TranscriptionFailure.configuration("Select a transcription provider in Settings"))
            }
            if (selection.key.isBlank()) {
                return fail(repo, pending, token, TranscriptionFailure.configuration("Add your transcription API key in Settings"))
            }
            val wav = try { repo.audio(pending) } catch (_: Exception) {
                return fail(repo, pending, token, TranscriptionFailure.configuration("The saved recording is unavailable"))
            }
            val profile = DictationLanguage.fromSaved(pending.languageProfile)
            val languages = profile.languageCode?.let { setOf(it) } ?: emptySet()
            val config = selection.config.copy(recognitionHint = profile.recognitionHint)
            val result = TranscriberClient.transcribeBlocking(wav, selection.key, Dictionary.load(prefs()), languages, config)
            val raw = result.text?.trim()
            if (raw.isNullOrBlank()) {
                return fail(repo, pending, token, result.failure ?: TranscriptionFailure.invalidResponse())
            }

            val draft = runCatching {
                DictationCleanup.prepare(raw, SnippetRepository(context).use { it.all() }, pending.tone)
            }.getOrNull()
            val expanded = draft?.expanded ?: raw
            var cleaned: String? = null
            if (pending.cleanupRequested && draft != null) {
                cleaned = cleanup(draft)
            }
            val record = DictationRecord(
                pending.id, pending.createdAt, raw, cleaned, pending.speakingMillis,
                if (pending.cleanupRequested) "AI Cleanup" else "Direct",
                if (draft?.hasSnippets == true) expanded else null,
                draft?.snippetState,
            )
            return if (repo.complete(id, token, record)) Outcome.Success(record.delivered)
            else Outcome.AlreadyClaimedOrDeleted
        }
    }

    private fun cleanup(draft: DictationCleanup.Draft): String? {
        val selection = try { ProviderProfiles(context).cleanupSelection() } catch (_: Exception) { return null }
        if (selection.key.isBlank()) return null
        val latch = CountDownLatch(1)
        var result: PostProcessor.Result? = null
        val prompt = draft.prompt(prefs().getString("custom_instructions", "").orEmpty(), Dictionary.load(prefs()))
        PostProcessor.process(draft.protectedText, prompt, selection.key, selection.config) {
            result = it; latch.countDown()
        }
        if (!latch.await(100, TimeUnit.SECONDS)) return null
        return draft.accept(result?.text)
    }

    private fun fail(
        repo: PendingDictationRepository,
        pending: PendingDictation,
        token: String,
        failure: TranscriptionFailure,
    ): Outcome {
        repo.markFailed(pending.id, token, failure, System.currentTimeMillis())
        return Outcome.Failed(failure)
    }

    private fun prefs() = context.getSharedPreferences("openwhispr", Context.MODE_PRIVATE)
}
