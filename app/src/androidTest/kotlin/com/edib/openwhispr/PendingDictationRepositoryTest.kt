package com.edib.openwhispr

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PendingDictationRepositoryTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val db = "pending-recovery-fixture.db"
    private val ids = mutableListOf<String>()

    @Before fun setup() { context.deleteDatabase(db) }
    @After fun cleanup() {
        PendingDictationRepository(context, db).use { repo -> ids.forEach(repo::delete) }
        context.deleteDatabase(db)
    }

    @Test fun persistsClaimsCompletesAtomicallyAndDeletesAudio() {
        val id = "pending-fixture-${System.nanoTime()}".also(ids::add)
        val pending = PendingDictationRepository(context, db).use { repo ->
            repo.enqueue(WavWriter.encode(byteArrayOf(1, 2, 3, 4)), PendingDictationRepository.Metadata(
                id = id, createdAt = 1_000, speakingMillis = 500, cleanupRequested = false,
                languageProfile = DictationLanguage.ENGLISH.name, tone = Tone.NEUTRAL))
        }
        val audio = java.io.File(context.filesDir, "pending-dictations-$db/${pending.audioName}")
        assertTrue(audio.isFile)
        PendingDictationRepository(context, db).use { repo ->
            assertNotNull(repo.claim(id, "first", 2_000, 5_000))
            assertNull(repo.claim(id, "second", 2_001, 5_001))
            assertFalse(repo.complete(id, "wrong", DictationRecord(id, 1_000, "wrong", null, 500, "Direct")))
            assertTrue(repo.complete(id, "first", DictationRecord(id, 1_000, "Recovered text", null, 500, "Direct")))
            assertNull(repo.get(id))
        }
        assertFalse(audio.exists())
        HistoryRepository(context, db).use {
            assertEquals("Recovered text", it.listBefore().single().delivered)
            assertEquals(1L, it.totals().recordings)
        }
    }

    @Test fun staleLeaseCanBeReclaimedAndDeleteDefeatsLateCompletion() {
        val id = "pending-delete-${System.nanoTime()}".also(ids::add)
        PendingDictationRepository(context, db).use { repo ->
            repo.enqueue(WavWriter.encode(byteArrayOf(1, 2)), PendingDictationRepository.Metadata(
                id = id, createdAt = 1_000, speakingMillis = 100, cleanupRequested = false,
                languageProfile = DictationLanguage.AUTO.name, tone = Tone.NEUTRAL))
            assertNotNull(repo.claim(id, "old", 2_000, 3_000))
            assertNotNull(repo.claim(id, "new", 3_000, 4_000))
            assertTrue(repo.delete(id))
            assertFalse(repo.complete(id, "new", DictationRecord(id, 1_000, "late", null, 100, "Direct")))
        }
        HistoryRepository(context, db).use { assertTrue(it.listBefore().isEmpty()) }
    }

    @Test fun expiredRecordingCannotBeClaimedAndItsAudioIsRemoved() {
        val id = "pending-expiry-${System.nanoTime()}".also(ids::add)
        val now = System.currentTimeMillis()
        PendingDictationRepository(context, db).use { repo ->
            val pending = repo.enqueue(WavWriter.encode(byteArrayOf(1, 2)),
                PendingDictationRepository.Metadata(id, now - 7 * RetentionPolicy.DAY_MILLIS,
                    100, false, DictationLanguage.AUTO.name, Tone.NEUTRAL))
            assertNull(repo.claim(id, "expired", now, now + 1000))
            assertEquals(1, repo.expire(now))
            assertNull(repo.get(id))
            assertFalse(java.io.File(context.filesDir, "pending-dictations-$db/${pending.audioName}").exists())
        }
    }
}
