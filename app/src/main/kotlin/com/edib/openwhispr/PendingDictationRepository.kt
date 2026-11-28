package com.edib.openwhispr

import android.content.ContentValues
import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

class PendingDictationRepository(
    context: Context,
    databaseName: String = "wisprlite.db",
) : AutoCloseable {
    private val app = context.applicationContext
    private val helper = HistoryDatabase(app, databaseName)
    private val directory = File(app.filesDir, if (databaseName == "wisprlite.db")
        "pending-dictations" else "pending-dictations-$databaseName").apply { mkdirs() }

    data class Metadata(
        val id: String = UUID.randomUUID().toString(),
        val createdAt: Long = System.currentTimeMillis(),
        val speakingMillis: Long,
        val cleanupRequested: Boolean,
        val languageProfile: String,
        val tone: Tone,
    )

    fun enqueue(wav: ByteArray, metadata: Metadata): PendingDictation {
        require(wav.isNotEmpty())
        val audioName = "${metadata.id}.wav"
        val target = safeFile(audioName)
        val part = safeFile("$audioName.part")
        try {
            FileOutputStream(part).use { out -> out.write(wav); out.fd.sync() }
            check(part.renameTo(target)) { "Could not commit pending audio" }
            helper.writableDatabase.insertOrThrow("pending_dictations", null, ContentValues().apply {
                put("id", metadata.id); put("created_at", metadata.createdAt); put("speaking_ms", metadata.speakingMillis)
                put("audio_name", audioName); put("cleanup_requested", if (metadata.cleanupRequested) 1 else 0)
                put("language_profile", metadata.languageProfile); put("tone", metadata.tone.name)
                put("state", PendingState.PENDING.name); put("attempts", 0); put("last_attempt_at", 0)
                put("claim_expires_at", 0)
            })
        } catch (e: Exception) {
            part.delete(); target.delete(); throw e
        }
        PendingDictationChanges.notifyChanged()
        return requireNotNull(get(metadata.id))
    }

    fun list(includeActive: Boolean = true): List<PendingDictation> {
        val where = if (includeActive) null else "state != ?"
        val args = if (includeActive) null else arrayOf(PendingState.RETRYING.name)
        return helper.readableDatabase.query("pending_dictations", COLUMNS, where, args, null, null,
            "created_at DESC, id DESC").use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.record()) } }
    }

    fun get(id: String): PendingDictation? = helper.readableDatabase.query(
        "pending_dictations", COLUMNS, "id=?", arrayOf(id), null, null, null
    ).use { if (it.moveToFirst()) it.record() else null }

    fun audio(record: PendingDictation): ByteArray = safeFile(record.audioName).readBytes()

    fun claim(id: String, token: String, now: Long, leaseUntil: Long): PendingDictation? {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val current = getFrom(db, id) ?: return null
            if (PendingDictationPolicy.expired(current.createdAt, now)) return null
            if (!PendingDictationPolicy.canClaim(current.state, current.claimExpiresAt, now)) return null
            val changed = db.update("pending_dictations", ContentValues().apply {
                put("state", PendingState.RETRYING.name); put("claim_token", token); put("claim_expires_at", leaseUntil)
                put("last_attempt_at", now); put("attempts", current.attempts + 1)
                putNull("failure_category"); putNull("failure_message")
            }, "id=?", arrayOf(id))
            if (changed != 1) return null
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        PendingDictationChanges.notifyChanged()
        return get(id)
    }

    fun markFailed(id: String, token: String, failure: TranscriptionFailure, now: Long): Boolean {
        val changed = helper.writableDatabase.update("pending_dictations", ContentValues().apply {
            put("state", PendingState.FAILED.name); put("failure_category", failure.category.name)
            put("failure_message", failure.userMessage); put("last_attempt_at", now)
            putNull("claim_token"); put("claim_expires_at", 0)
        }, "id=? AND claim_token=?", arrayOf(id, token)) == 1
        if (changed) PendingDictationChanges.notifyChanged()
        return changed
    }

    fun complete(id: String, token: String, record: DictationRecord): Boolean {
        val db = helper.writableDatabase
        var audioName: String? = null
        var completed = false
        db.beginTransaction()
        try {
            val pending = getFrom(db, id)
            if (pending != null && pending.claimToken == token) {
                HistoryDatabase.insertSuccessful(db, record)
                completed = db.delete("pending_dictations", "id=? AND claim_token=?", arrayOf(id, token)) == 1
                if (completed) audioName = pending.audioName
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        if (completed) {
            audioName?.let { runCatching { safeFile(it).delete() } }
            PendingDictationChanges.notifyChanged()
        }
        return completed
    }

    fun delete(id: String): Boolean {
        val record = get(id) ?: return false
        val deleted = helper.writableDatabase.delete("pending_dictations", "id=?", arrayOf(id)) == 1
        if (deleted) {
            safeFile(record.audioName).delete()
            PendingDictationChanges.notifyChanged()
        }
        return deleted
    }

    fun expire(now: Long): Int {
        val expired = list().filter { PendingDictationPolicy.expired(it.createdAt, now) }
        expired.forEach { delete(it.id) }
        sweepOrphans()
        return expired.size
    }

    fun sweepOrphans() {
        val names = list().mapTo(mutableSetOf()) { it.audioName }
        val cutoff = System.currentTimeMillis() - RetentionPolicy.DAY_MILLIS
        directory.listFiles()?.forEach { file ->
            if (file.lastModified() < cutoff &&
                ((file.extension == "wav" && file.name !in names) || file.name.endsWith(".wav.part"))) file.delete()
        }
    }

    private fun safeFile(name: String): File {
        require(name == File(name).name)
        val file = File(directory, name)
        require(file.canonicalFile.parentFile == directory.canonicalFile)
        return file
    }

    private fun getFrom(db: android.database.sqlite.SQLiteDatabase, id: String): PendingDictation? =
        db.query("pending_dictations", COLUMNS, "id=?", arrayOf(id), null, null, null)
            .use { if (it.moveToFirst()) it.record() else null }

    private fun android.database.Cursor.record() = PendingDictation(
        getString(0), getLong(1), getLong(2), getString(3), getInt(4) != 0, getString(5),
        runCatching { Tone.valueOf(getString(6)) }.getOrDefault(Tone.NEUTRAL), PendingState.valueOf(getString(7)),
        if (isNull(8)) null else runCatching { TranscriptionFailure.Category.valueOf(getString(8)) }.getOrNull(),
        if (isNull(9)) null else getString(9), getInt(10), getLong(11),
        if (isNull(12)) null else getString(12), getLong(13),
    )

    override fun close() = helper.close()

    companion object {
        private val COLUMNS = arrayOf("id", "created_at", "speaking_ms", "audio_name", "cleanup_requested",
            "language_profile", "tone", "state", "failure_category", "failure_message", "attempts",
            "last_attempt_at", "claim_token", "claim_expires_at")
    }
}

object PendingDictationChanges {
    private val listeners = java.util.concurrent.CopyOnWriteArraySet<() -> Unit>()
    fun add(listener: () -> Unit) { listeners += listener }
    fun remove(listener: () -> Unit) { listeners -= listener }
    fun notifyChanged() = listeners.forEach { runCatching(it) }
}
