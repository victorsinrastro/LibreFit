/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.librefit.gzclp.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.hilt.work.HiltWorker
import androidx.room.ExperimentalRoomApi
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.text.DateFormat
import java.security.KeyStore
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.Date
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.librefit.BuildConfig
import org.librefit.db.AppDatabase
import org.librefit.db.dao.GzclpDao
import org.librefit.db.dao.TrainingDataDao
import org.librefit.db.entity.GzclpExerciseWithSets
import org.librefit.db.entity.GzclpSessionWithDetails
import org.librefit.db.entity.TrainingSyncStateEntity

private const val SOURCE_CONTRACT = "librefit-training"
private const val UNIQUE_WORK = "librefit-training-vault-sync"
private const val UNIQUE_STATUS_WORK = "librefit-training-vault-status"
private const val INPUT_STATUS_ONLY = "status_only"
private const val TOKEN_KEY_ALIAS = "librefit-training-sync-token-v1"
private const val SYNC_PAGE_SIZE = 25
private const val IMPORT_STATUS_RECHECK_DELAY_MILLIS = 60L * 60 * 1000

/** URL and bearer credential storage. The credential is AES/GCM-encrypted by an Android Keystore key. */
@Singleton
class TrainingSyncConfigStore @Inject constructor(@ApplicationContext context: Context) {
    private val file = File(context.noBackupFilesDir, "training-sync-config.json")
    private val lock = Any()

    data class Config(val baseUrl: String, val token: String)

    fun configured(): Boolean = read() != null

    fun baseUrl(): String = read()?.baseUrl.orEmpty()

    fun read(): Config? = synchronized(lock) {
        if (!file.isFile) return@synchronized null
        runCatching {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            val baseUrl = validateBaseUrl(json.getString("base_url"))
            val encrypted = Base64.decode(json.getString("token"), Base64.NO_WRAP)
            require(encrypted.size > 12)
            val iv = encrypted.copyOfRange(0, 12)
            val ciphertext = encrypted.copyOfRange(12, encrypted.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            Config(baseUrl, String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8))
        }.getOrNull()
    }

    fun save(baseUrl: String, token: String) = synchronized(lock) {
        if (baseUrl.isBlank() && token.isBlank()) {
            file.delete()
            return@synchronized
        }
        val validUrl = validateBaseUrl(baseUrl)
        require(token.isNotBlank() && token.length <= 4096 && token.all { it.code in 33..126 }) {
            "Enter a valid receiver token"
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.iv + cipher.doFinal(token.toByteArray(StandardCharsets.UTF_8))
        val temporary = File(file.parentFile, "${file.name}.tmp")
        temporary.writeText(JSONObject().put("base_url", validUrl)
            .put("token", Base64.encodeToString(encrypted, Base64.NO_WRAP)).toString(), Charsets.UTF_8)
        check(temporary.renameTo(file)) { "Could not save sync settings" }
    }

    private fun validateBaseUrl(value: String): String {
        val trimmed = value.trim().trimEnd('/')
        val uri = runCatching { URI(trimmed) }.getOrElse { throw IllegalArgumentException("Enter a valid HTTPS receiver URL") }
        require(uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank() &&
            uri.userInfo == null && uri.query == null && uri.fragment == null &&
            (uri.path.isNullOrEmpty() || uri.path == "/")) {
            "Receiver URL must be an HTTPS origin"
        }
        return "https://${uri.rawAuthority}"
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(TOKEN_KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(TOKEN_KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build())
        return generator.generateKey()
    }
}

/** Reconciles completed sessions into a durable latest-revision outbox. */
@Singleton
class TrainingSyncCoordinator @Inject constructor(
    private val database: AppDatabase,
    private val gzclp: GzclpDao,
    private val trainingData: TrainingDataDao,
    private val config: TrainingSyncConfigStore,
    @ApplicationContext private val context: Context
) {
    private val reconcileMutex = Mutex()

    @OptIn(ExperimentalRoomApi::class)
    fun watchInvalidations(scope: kotlinx.coroutines.CoroutineScope) {
        scope.launchOnIo {
            var initial = true
            database.invalidationTracker.createFlow(
                "gzclp_sessions", "gzclp_session_exercises", "gzclp_sets",
                "training_events", "training_plans", "training_blocks", "gzclp_program",
                emitInitialState = true
            ).collect {
                reconcileAndSchedule(force = initial)
                initial = false
            }
        }
    }

    fun observeStatus(): Flow<List<TrainingSyncStateEntity>> = trainingData.observeSyncStates()

    suspend fun mergeRestoredOutbox(
        previous: List<TrainingSyncStateEntity>,
        restored: List<TrainingSyncStateEntity>,
        sessions: List<org.librefit.db.entity.GzclpSessionEntity>
    ) {
        val now = System.currentTimeMillis()
        mergeOutboxAfterRestore(previous, restored, sessions, now,
            BuildConfig.VERSION_NAME).forEach { trainingData.upsertSyncState(it) }
    }

    suspend fun reconcileAndSchedule(force: Boolean = false) = reconcileMutex.withLock {
        val now = System.currentTimeMillis()
        val completed = gzclp.completedSessionsAsc().mapNotNull { gzclp.session(it.id) }
        val latestById = completed.associateBy { it.session.id }
        val oldStates = trainingData.syncStates().associateBy { it.sessionId }
        var changed = false
        completed.forEach { details ->
            val old = oldStates[details.session.id]
            var sourceSessionId = details.session.syncId ?: old?.sourceSessionId ?: UUID.randomUUID().toString()
            if (details.session.syncId == null) {
                gzclp.assignSyncId(details.session.id, sourceSessionId)
                sourceSessionId = gzclp.session(details.session.id)?.session?.syncId ?: return@forEach
            }
            val plan = trainingData.planForSession(details.session.id)
            val block = plan?.let { trainingData.block(it.blockId) }
            val events = trainingData.eventsForSession(details.session.id)
            val unit = block?.initialProgramJson?.let { raw ->
                runCatching { JSONObject(raw).optString("unit").takeIf(String::isNotBlank) }.getOrNull()
            }
            val snapshot = sessionRecord(details, sourceSessionId, plan, block, unit, events)
            val hash = sha256(canonicalJson(snapshot))
            if (old?.recordState == "COMPLETED" && old.snapshotHash == hash) {
                if (force && old.status == "FAILED") {
                    trainingData.upsertSyncState(old.copy(status = "PENDING", attemptCount = 0,
                        statusChecks = 0, lastError = null, updatedAtMillis = now))
                    changed = true
                }
                return@forEach
            }
            val revision = nextSessionRevision(old?.revision, events.size.toLong(), old?.lastError)
            snapshot.put("revision", revision)
            val runId = stableUuid("run:$sourceSessionId:$revision")
            val chunkId = stableUuid("chunk:$sourceSessionId:$revision")
            trainingData.upsertSyncState(TrainingSyncStateEntity(
                sessionId = details.session.id,
                sourceSessionId = sourceSessionId,
                revision = revision,
                snapshotHash = hash,
                payloadJson = buildIngestPayload(snapshot, runId, chunkId,
                    Instant.ofEpochMilli(now).toString(), BuildConfig.VERSION_NAME).toString(),
                runId = runId,
                recordState = "COMPLETED",
                status = "PENDING",
                attemptCount = 0,
                statusChecks = 0,
                createdAtMillis = now,
                updatedAtMillis = now
            ))
            changed = true
        }
        oldStates.values.filter { it.recordState == "COMPLETED" && it.sessionId !in latestById }
            .forEach { old ->
                val revision = nextSessionRevision(old.revision, 0, old.lastError)
                val tombstone = tombstoneRecord(old.sourceSessionId, revision)
                val runId = stableUuid("run:${old.sourceSessionId}:$revision")
                val chunkId = stableUuid("chunk:${old.sourceSessionId}:$revision")
                trainingData.upsertSyncState(old.copy(revision = revision,
                    snapshotHash = sha256(canonicalJson(tombstone)),
                    payloadJson = buildIngestPayload(tombstone, runId, chunkId,
                        Instant.ofEpochMilli(now).toString(), BuildConfig.VERSION_NAME).toString(),
                    runId = runId, recordState = "DELETED",
                    status = "PENDING", attemptCount = 0, statusChecks = 0,
                    createdAtMillis = now, updatedAtMillis = now, lastError = null))
                changed = true
            }
        if (force || changed) enqueue()
    }

    suspend fun saveConfig(baseUrl: String, token: String) {
        val oldConfig = config.read()
        config.save(baseUrl, token)
        val newConfig = config.read()
        if (oldConfig != newConfig) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK)
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_STATUS_WORK)
        }
        if (newConfig == null) return
        if (oldConfig?.baseUrl != newConfig.baseUrl)
            trainingData.resetSyncStatesForReplay(System.currentTimeMillis())
        reconcileAndSchedule(force = true)
    }

    private fun enqueue() {
        if (config.configured()) enqueueTrainingSync(context)
    }
}

@HiltWorker
class LibrefitTrainingSyncWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val trainingData: TrainingDataDao,
    private val configStore: TrainingSyncConfigStore
) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val config = configStore.read() ?: return@withContext Result.success()
        val statusOnly = inputData.getBoolean(INPUT_STATUS_ONLY, false)
        val items = if (statusOnly) trainingData.receivedSyncStatesToCheck(SYNC_PAGE_SIZE)
            else trainingData.pendingSyncStatesToProcess(SYNC_PAGE_SIZE)
        var shouldRetry = false
        for (item in items) {
            if (configStore.read() != config) return@withContext Result.success()
            val latest = trainingData.syncState(item.sessionId) ?: continue
            val next = try {
                if (statusOnly) checkReceived(latest, config) else uploadPending(latest, config)
            } catch (failure: SyncHttpFailure) {
                if (failure.retryable && latest.attemptCount < 5) {
                    shouldRetry = true
                    latest.copy(attemptCount = latest.attemptCount + 1,
                        updatedAtMillis = System.currentTimeMillis(), lastError = failure.safeCode)
                } else latest.copy(status = "FAILED", attemptCount = latest.attemptCount + 1,
                    updatedAtMillis = System.currentTimeMillis(), lastError = failure.safeCode)
            } catch (_: Exception) {
                if (latest.attemptCount < 5) {
                    shouldRetry = true
                    latest.copy(attemptCount = latest.attemptCount + 1,
                        updatedAtMillis = System.currentTimeMillis(), lastError = "NETWORK_ERROR")
                } else latest.copy(status = "FAILED", attemptCount = latest.attemptCount + 1,
                    updatedAtMillis = System.currentTimeMillis(), lastError = "NETWORK_ERROR")
            }
            if (configStore.read() == config) {
                trainingData.updateSyncStateIfCurrent(next.sessionId, next.revision,
                    latest.updatedAtMillis, next.status, next.attemptCount, next.statusChecks,
                    next.updatedAtMillis, next.lastSuccessAtMillis, next.lastError)
            } else return@withContext Result.success()
        }
        when {
            shouldRetry -> Result.retry()
            statusOnly && trainingData.hasReceivedSyncStatesToCheck() -> Result.retry()
            statusOnly && trainingData.hasReceivedSyncStates() -> {
                enqueueTrainingStatusCheck(applicationContext, IMPORT_STATUS_RECHECK_DELAY_MILLIS)
                Result.success()
            }
            !statusOnly && trainingData.hasPendingSyncStates() -> {
                enqueueTrainingSync(applicationContext)
                Result.success()
            }
            !statusOnly && trainingData.hasReceivedSyncStates() -> {
                enqueueTrainingStatusCheck(applicationContext, 5_000, replaceExisting = true)
                Result.success()
            }
            else -> Result.success()
        }
    }

    private fun uploadPending(item: TrainingSyncStateEntity,
        config: TrainingSyncConfigStore.Config): TrainingSyncStateEntity {
        if (item.status != "PENDING") return item
        if (configStore.read() != config) return item
        val runId = item.runId ?: throw SyncHttpFailure(false, "MISSING_RUN_ID")
        val payload = JSONObject(item.payloadJson ?: throw SyncHttpFailure(false, "MISSING_PAYLOAD"))
        if (payload.optString("run_id") != runId) throw SyncHttpFailure(false, "INVALID_PAYLOAD")
        val response = request("POST", "${config.baseUrl}/ingest", config.token, canonicalJson(payload))
        if (response.code !in 200..299) throw SyncHttpFailure(response.code >= 500, "HTTP_${response.code}")
        return item.copy(status = "RECEIVED", attemptCount = item.attemptCount + 1,
            updatedAtMillis = System.currentTimeMillis(), lastError = null)
    }

    private fun checkReceived(item: TrainingSyncStateEntity,
        config: TrainingSyncConfigStore.Config): TrainingSyncStateEntity {
        if (item.status != "RECEIVED") return item
        val runId = item.runId ?: throw SyncHttpFailure(false, "MISSING_RUN_ID")
        if (configStore.read() != config) return item
        val response = request("GET", "${config.baseUrl}/runs/$runId", config.token, null)
        if (response.code !in 200..299) throw SyncHttpFailure(response.code >= 500, "HTTP_${response.code}")
        val summary = JSONObject(response.body)
        val statuses = summary.optJSONObject("statuses") ?: JSONObject()
        val outcomes = summary.optJSONObject("source_outcomes") ?: JSONObject()
        val sourceRevision = summary.optLong("source_revision", -1L).takeIf { it >= 0L }
        val statusChecks = item.statusChecks + 1
        return if (statuses.optInt("imported", 0) >= 1 && outcomes.optInt("stale", 0) >= 1) {
            item.copy(status = "SUPERSEDED", statusChecks = statusChecks,
                updatedAtMillis = System.currentTimeMillis(),
                lastError = sourceRevision?.let { "NEWER_VAULT_REVISION:$it" } ?: "NEWER_VAULT_REVISION")
        } else if (statuses.optInt("imported", 0) >= 1) {
            item.copy(status = "PERSISTED", statusChecks = statusChecks,
                updatedAtMillis = System.currentTimeMillis(), lastSuccessAtMillis = System.currentTimeMillis(),
                lastError = null)
        } else if (statusChecks >= 5) {
            item.copy(status = "RECEIVED", statusChecks = statusChecks,
                updatedAtMillis = System.currentTimeMillis(), lastError = "IMPORT_PENDING")
        } else item.copy(status = "RECEIVED", statusChecks = statusChecks,
            updatedAtMillis = System.currentTimeMillis(), lastError = null)
    }

    private data class HttpResponse(val code: Int, val body: String)

    private fun request(method: String, endpoint: String, token: String, body: String?): HttpResponse {
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = false
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/json")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        return try {
            if (body != null) connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..399) connection.inputStream else connection.errorStream
            HttpResponse(code, stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty())
        } finally { connection.disconnect() }
    }
}

private class SyncHttpFailure(val retryable: Boolean, val safeCode: String) : Exception()

private fun enqueueTrainingSync(context: Context) {
    val builder = OneTimeWorkRequestBuilder<LibrefitTrainingSyncWorker>()
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, java.util.concurrent.TimeUnit.MINUTES)
    WorkManager.getInstance(context).enqueueUniqueWork(UNIQUE_WORK,
        ExistingWorkPolicy.APPEND_OR_REPLACE, builder.build())
}

private fun enqueueTrainingStatusCheck(context: Context, delayMillis: Long, replaceExisting: Boolean = false) {
    val request = OneTimeWorkRequestBuilder<LibrefitTrainingSyncWorker>()
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, java.util.concurrent.TimeUnit.MINUTES)
        .setInputData(workDataOf(INPUT_STATUS_ONLY to true))
        .setInitialDelay(delayMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
        .build()
    WorkManager.getInstance(context).enqueueUniqueWork(UNIQUE_STATUS_WORK,
        if (replaceExisting) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE,
        request)
}

internal fun sessionRecord(
    details: GzclpSessionWithDetails,
    sourceSessionId: String,
    plan: org.librefit.db.entity.TrainingPlanEntity?,
    block: org.librefit.db.entity.TrainingBlockEntity?,
    weightUnit: String?,
    sourceEvents: List<org.librefit.db.entity.TrainingEventEntity>
): JSONObject {
    val session = details.session
    val exercises = JSONArray()
    details.exercises.sortedBy { it.exercise.position }.forEach { item -> exercises.put(exerciseJson(item)) }
    val events = JSONArray()
    sourceEvents.forEach { event ->
        events.put(JSONObject()
            .put("id", event.id).put("kind", event.kind).put("subject_type", event.subjectType)
            .put("subject_id", event.subjectId).put("recorded_at_utc", timestamp(event.recordedAtMillis))
            .put("provenance", event.provenance).put("time_quality", event.timeQuality))
    }
    val blockJson = block?.let { JSONObject()
        .put("id", it.id).put("program_id", it.programId)
        .put("started_at_utc", it.startedAtMillis?.let(::timestamp) ?: JSONObject.NULL)
        .put("ended_at_utc", it.endedAtMillis?.let(::timestamp) ?: JSONObject.NULL)
        .put("first_workout_index", it.firstWorkoutIndex)
        .put("rotation", jsonArrayOrEmpty(it.rotationJson))
        .put("initial_program", filteredProgram(it.initialProgramJson)) } ?: JSONObject.NULL
    val planJson = plan?.let { value -> JSONObject()
        .put("id", value.id).put("block_id", value.blockId).put("workout_index", value.workoutIndex)
        .put("created_at_utc", value.createdAtMillis?.let(::timestamp) ?: JSONObject.NULL)
        .put("started_at_utc", value.startedAtMillis?.let(::timestamp) ?: JSONObject.NULL)
        .put("completed_at_utc", value.completedAtMillis?.let(::timestamp) ?: JSONObject.NULL)
        .put("status", value.status)
        .put("template_snapshot", filteredSnapshotArray(value.templateSnapshotJson, "template"))
        .put("progression_snapshot", filteredSnapshotArray(value.progressionSnapshotJson, "progression"))
    } ?: JSONObject.NULL
    return JSONObject()
        .put("session_id", sourceSessionId)
        .put("revision", 0)
        .put("state", "COMPLETED")
        .put("started_at_utc", timestamp(session.startedAt))
        .put("finished_at_utc", session.finishedAt?.let(::timestamp) ?: JSONObject.NULL)
        .put("time_zone_id", session.timeZoneId ?: JSONObject.NULL)
        .put("active_elapsed_ms", session.activeElapsedMillis ?: JSONObject.NULL)
        .put("workout_index", session.workoutIndex)
        .put("progression_applied", session.progressionApplied)
        .put("weight_unit", weightUnit?.takeIf { it == "KG" || it == "LB" } ?: JSONObject.NULL)
        .put("provenance", "LIBREFIT")
        .put("block", blockJson)
        .put("plan", planJson)
        .put("events", events)
        .put("exercises", exercises)
}

private fun exerciseJson(item: GzclpExerciseWithSets): JSONObject {
    val value = item.exercise
    val sets = JSONArray()
    item.sets.sortedBy { it.position }.forEach { set ->
        val completed = set.completed
        sets.put(JSONObject()
            .put("id", set.id).put("position", set.position)
            .put("target_reps", set.targetReps)
            .put("actual_reps", if (completed) set.actualReps else JSONObject.NULL)
            .put("target_load_grams", set.targetGrams)
            .put("actual_load_grams", if (completed) set.actualGrams else JSONObject.NULL)
            .put("completed", completed)
            .put("status", if (completed) "COMPLETED" else "OMITTED")
            .put("warmup", set.warmup).put("amrap", set.amrap)
            .put("rir", set.rir ?: JSONObject.NULL)
            .put("created_at_utc", set.createdAtMillis?.let(::timestamp) ?: JSONObject.NULL)
            .put("completed_at_utc", set.completedAtMillis?.let(::timestamp) ?: JSONObject.NULL)
            .put("last_edited_at_utc", set.lastEditedAtMillis?.let(::timestamp) ?: JSONObject.NULL))
    }
    return JSONObject()
        .put("id", value.id).put("template_id", value.templateId)
        .put("progression_key", value.progressionKey).put("exercise_id", value.exerciseId)
        .put("name", value.exerciseName).put("tier", value.tier).put("stage", value.stage)
        .put("position", value.position).put("load_meaning", value.loadMeaning ?: JSONObject.NULL)
        .put("recommended_grams", value.recommendedGrams).put("target_sets", value.targetSets)
        .put("target_reps", value.targetReps).put("skipped", value.skipped)
        .put("scheme_customized", value.schemeCustomized)
        .put("next_recommended_grams", value.nextRecommendedGrams ?: JSONObject.NULL)
        .put("next_stage", value.nextStage ?: JSONObject.NULL).put("sets", sets)
}

private fun tombstoneRecord(sessionId: String, revision: Long) = JSONObject()
    .put("session_id", sessionId).put("revision", revision).put("state", "DELETED")
    .put("started_at_utc", JSONObject.NULL).put("finished_at_utc", JSONObject.NULL)
    .put("time_zone_id", JSONObject.NULL).put("active_elapsed_ms", JSONObject.NULL)
    .put("workout_index", JSONObject.NULL).put("progression_applied", false)
    .put("weight_unit", JSONObject.NULL).put("provenance", "LIBREFIT")
    .put("block", JSONObject.NULL).put("plan", JSONObject.NULL)
    .put("events", JSONArray()).put("exercises", JSONArray())

private fun filteredProgram(value: String?): Any {
    if (value.isNullOrBlank()) return JSONObject.NULL
    val source = runCatching { JSONObject(value) }.getOrNull() ?: return JSONObject.NULL
    val allowed = listOf("unit" to "unit", "daysPerWeek" to "days_per_week",
        "t1RestSeconds" to "t1_rest_seconds", "t2RestSeconds" to "t2_rest_seconds",
        "t3RestSeconds" to "t3_rest_seconds", "autoRest" to "auto_rest",
        "barGrams" to "bar_grams", "plateInventory" to "plate_inventory",
        "warmupTemplate" to "warmup_template")
    return JSONObject().also { target -> allowed.forEach { (sourceKey, targetKey) ->
        if (source.has(sourceKey)) target.put(targetKey,
            if (sourceKey == "autoRest") sqliteBoolean(source.opt(sourceKey)) else source.get(sourceKey))
    } }
}

private fun filteredSnapshotArray(value: String?, kind: String): JSONArray {
    val source = runCatching { JSONArray(value ?: "[]") }.getOrNull() ?: return JSONArray()
    val fields = if (kind == "template") listOf("id" to "id", "workoutIndex" to "workout_index",
        "position" to "position", "exerciseId" to "exercise_id", "exerciseName" to "exercise_name",
        "tier" to "tier", "progressionKey" to "progression_key", "enabled" to "enabled")
    else listOf("progressionKey" to "progression_key", "exerciseId" to "exercise_id", "tier" to "tier",
        "stage" to "stage", "recommendedGrams" to "recommended_grams", "incrementGrams" to "increment_grams",
        "cycleStartGrams" to "cycle_start_grams", "pendingReset" to "pending_reset",
        "targetSetsOverride" to "target_sets_override", "targetRepsOverride" to "target_reps_override")
    return JSONArray().also { target -> for (index in 0 until source.length()) {
        val row = source.optJSONObject(index) ?: continue
        target.put(JSONObject().also { safe -> fields.forEach { (sourceKey, targetKey) ->
            if (row.has(sourceKey)) safe.put(targetKey,
                if (sourceKey == "enabled" || sourceKey == "pendingReset") sqliteBoolean(row.opt(sourceKey))
                else row.get(sourceKey))
        } })
    } }
}

private fun jsonArrayOrEmpty(value: String?): JSONArray = runCatching { JSONArray(value ?: "[]") }.getOrElse { JSONArray() }
private fun sqliteBoolean(value: Any?): Boolean = when (value) {
    is Boolean -> value
    is Number -> value.toInt() != 0
    else -> false
}
internal fun nextSessionRevision(oldRevision: Long?, eventCount: Long, lastError: String?): Long {
    val remoteRevision = lastError?.takeIf { it.startsWith("NEWER_VAULT_REVISION:") }
        ?.substringAfter(':')?.toLongOrNull() ?: 0L
    return maxOf(oldRevision?.plus(1) ?: 1L, eventCount + 1, remoteRevision + 1)
}
internal fun mergeOutboxAfterRestore(
    previous: List<TrainingSyncStateEntity>,
    restored: List<TrainingSyncStateEntity>,
    sessions: List<org.librefit.db.entity.GzclpSessionEntity>,
    now: Long,
    appVersion: String
): List<TrainingSyncStateEntity> {
    val restoredSources = restored.mapTo(mutableSetOf()) { it.sourceSessionId }
    val previousBySource = previous.associateBy { it.sourceSessionId }
    val sessionsBySource = sessions.mapNotNull { session ->
        session.syncId?.let { it to session }
    }.toMap()
    val occupiedIds = (restored.map { it.sessionId } + sessions.map { it.id }).toMutableSet()
    var candidateId = -1L
    return buildList {
        restored.forEach { row ->
            val previousRow = previousBySource[row.sourceSessionId]
            val session = sessionsBySource[row.sourceSessionId]
            val remoteRevisionError = listOfNotNull(previousRow?.lastError, row.lastError)
                .filter { it.startsWith("NEWER_VAULT_REVISION:") }
                .maxByOrNull { it.substringAfter(':').toLongOrNull() ?: 0L }
            val restoredStateMatchesSession = when (session?.status) {
                "COMPLETED" -> row.recordState == "COMPLETED"
                "ACTIVE" -> row.recordState == "ACTIVE"
                else -> row.recordState == "DELETED"
            }
            val sameSnapshot = previousRow != null &&
                previousRow.snapshotHash == row.snapshotHash &&
                previousRow.recordState == row.recordState && restoredStateMatchesSession
            when {
                previousRow != null && !sameSnapshot -> {
                    val revision = maxOf(previousRow.revision, row.revision)
                    if (session?.status == "COMPLETED") {
                        // Force reconciliation to serialize the restored content at a revision
                        // newer than either outbox copy and any revision reported by the vault.
                        add(row.copy(sessionId = session.id, revision = revision, snapshotHash = "",
                            payloadJson = null, runId = null, recordState = "COMPLETED", status = "LOCAL",
                            attemptCount = 0, statusChecks = 0, updatedAtMillis = now,
                            lastError = remoteRevisionError))
                    } else if (session?.status == "ACTIVE") {
                        add(row.copy(sessionId = session.id, revision = revision,
                            recordState = "ACTIVE", status = "LOCAL", attemptCount = 0,
                            statusChecks = 0, updatedAtMillis = now, lastError = remoteRevisionError))
                    } else {
                        val tombstoneRevision = nextSessionRevision(revision, 0, remoteRevisionError)
                        val record = tombstoneRecord(row.sourceSessionId, tombstoneRevision)
                        val runId = stableUuid("run:${row.sourceSessionId}:$tombstoneRevision")
                        val chunkId = stableUuid("chunk:${row.sourceSessionId}:$tombstoneRevision")
                        add(row.copy(sessionId = session?.id ?: row.sessionId,
                            revision = tombstoneRevision,
                            snapshotHash = sha256(canonicalJson(record)),
                            payloadJson = buildIngestPayload(record, runId, chunkId,
                                Instant.ofEpochMilli(now).toString(), appVersion).toString(),
                            runId = runId, recordState = "DELETED", status = "PENDING",
                            attemptCount = 0, statusChecks = 0, updatedAtMillis = now, lastError = null))
                    }
                }
                previousRow != null -> {
                    val newest = if (previousRow.revision >= row.revision) previousRow else row
                    val maxRevision = maxOf(previousRow.revision, row.revision)
                    val vaultRevision = remoteRevisionError?.substringAfter(':')?.toLongOrNull() ?: 0L
                    if (vaultRevision > maxRevision && session?.status == "COMPLETED") {
                        // The backup can contain the same snapshot at a higher local revision
                        // than the stale row. Keep the vault's revision anchor and force a new
                        // reconciliation so that unchanged content is sent above that anchor.
                        add(row.copy(sessionId = session.id, revision = maxRevision, snapshotHash = "",
                            payloadJson = null, runId = null, recordState = "COMPLETED", status = "LOCAL",
                            attemptCount = 0, statusChecks = 0, updatedAtMillis = now,
                            lastError = remoteRevisionError))
                    } else if (session?.status == "ACTIVE") {
                        add(row.copy(sessionId = session.id, revision = maxRevision,
                            recordState = "ACTIVE", status = "LOCAL", updatedAtMillis = now,
                            lastError = remoteRevisionError ?: row.lastError))
                    } else if ((newest.recordState == "DELETED" && newest.status == "SUPERSEDED") ||
                        vaultRevision > maxRevision) {
                        val revision = nextSessionRevision(maxRevision, 0, remoteRevisionError)
                        val record = tombstoneRecord(row.sourceSessionId, revision)
                        val runId = stableUuid("run:${row.sourceSessionId}:$revision")
                        val chunkId = stableUuid("chunk:${row.sourceSessionId}:$revision")
                        add(newest.copy(sessionId = session?.id ?: newest.sessionId, revision = revision,
                            snapshotHash = sha256(canonicalJson(record)),
                            payloadJson = buildIngestPayload(record, runId, chunkId,
                                Instant.ofEpochMilli(now).toString(), appVersion).toString(),
                            runId = runId, status = "PENDING", attemptCount = 0, statusChecks = 0,
                            updatedAtMillis = now, lastError = null))
                    } else add(newest.copy(sessionId = session?.id ?: newest.sessionId))
                }
                row.recordState == "DELETED" && row.status == "SUPERSEDED" -> {
                    val revision = nextSessionRevision(row.revision, 0, row.lastError)
                    val record = tombstoneRecord(row.sourceSessionId, revision)
                    val runId = stableUuid("run:${row.sourceSessionId}:$revision")
                    val chunkId = stableUuid("chunk:${row.sourceSessionId}:$revision")
                    add(row.copy(revision = revision,
                        snapshotHash = sha256(canonicalJson(record)),
                        payloadJson = buildIngestPayload(record, runId, chunkId,
                            Instant.ofEpochMilli(now).toString(), appVersion).toString(),
                        runId = runId, status = "PENDING", attemptCount = 0, statusChecks = 0,
                        updatedAtMillis = now, lastError = null))
                }
                row.recordState == "DELETED" && row.status == "FAILED" ->
                    add(row.copy(status = "PENDING", attemptCount = 0, statusChecks = 0,
                        updatedAtMillis = now))
                else -> add(row)
            }
        }
        previous.distinctBy { it.sourceSessionId }
            .filter { it.sourceSessionId !in restoredSources }
            .forEach { old ->
                val session = sessionsBySource[old.sourceSessionId]
                val recordedVaultRevision = old.lastError?.takeIf {
                    it.startsWith("NEWER_VAULT_REVISION:")
                }?.substringAfter(':')?.toLongOrNull() ?: 0L
                val targetId = if (session != null && session.id !in restored.map { it.sessionId }) {
                    session.id
                } else {
                    while (candidateId in occupiedIds) candidateId--
                    candidateId.also { occupiedIds += it; candidateId-- }
                }
                if (session?.status == "COMPLETED" &&
                    (old.recordState != "COMPLETED" || old.status == "SUPERSEDED" ||
                        recordedVaultRevision > old.revision)) {
                    // A restored completed session wins over a pre-restore tombstone or
                    // stale result. Force reconciliation so it advances past the vault's
                    // acknowledged revision instead of replaying the stale payload.
                    add(old.copy(sessionId = targetId, revision = old.revision, snapshotHash = "",
                        payloadJson = null, runId = null, recordState = "COMPLETED", status = "LOCAL",
                        attemptCount = 0, statusChecks = 0, updatedAtMillis = now))
                } else if (session?.status == "COMPLETED") {
                    add(old.copy(sessionId = targetId, recordState = "COMPLETED"))
                } else if (old.recordState == "DELETED" && old.status == "PERSISTED") {
                    add(old.copy(sessionId = targetId))
                } else if (session != null && session.id == targetId && session.status == "ACTIVE") {
                    add(old.copy(sessionId = targetId, recordState = "ACTIVE", status = "LOCAL",
                        updatedAtMillis = now))
                } else if (old.recordState == "DELETED" && old.status == "SUPERSEDED") {
                    val revision = nextSessionRevision(old.revision, 0, old.lastError)
                    val record = tombstoneRecord(old.sourceSessionId, revision)
                    val runId = stableUuid("run:${old.sourceSessionId}:$revision")
                    val chunkId = stableUuid("chunk:${old.sourceSessionId}:$revision")
                    add(old.copy(sessionId = targetId, revision = revision,
                        snapshotHash = sha256(canonicalJson(record)),
                        payloadJson = buildIngestPayload(record, runId, chunkId,
                            Instant.ofEpochMilli(now).toString(), appVersion).toString(),
                        runId = runId, recordState = "DELETED", status = "PENDING",
                        attemptCount = 0, statusChecks = 0, updatedAtMillis = now, lastError = null))
                } else {
                    add(old.copy(sessionId = targetId,
                        recordState = if (session != null) session.status else "COMPLETED",
                        status = if (session?.status == "ACTIVE") "LOCAL" else "PENDING",
                        attemptCount = 0, statusChecks = 0, updatedAtMillis = now))
                }
            }
    }
}
internal fun trainingSyncStatusText(rows: List<TrainingSyncStateEntity>): String {
    val persisted = rows.count { it.status == "PERSISTED" }
    val received = rows.count { it.status == "RECEIVED" }
    val pending = rows.count { it.status == "PENDING" }
    val failed = rows.count { it.status == "FAILED" }
    val superseded = rows.count { it.status == "SUPERSEDED" }
    val dateFormat = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    val lastSuccess = rows.mapNotNull { it.lastSuccessAtMillis }.maxOrNull()
        ?.let { dateFormat.format(Date(it)) } ?: "none"
    val errorCode = rows.filter { !it.lastError.isNullOrBlank() }
        .maxByOrNull { it.updatedAtMillis }?.lastError
    val lastError = when {
        errorCode == null -> "none"
        errorCode == "NETWORK_ERROR" -> "network error"
        errorCode == "IMPORT_PENDING" -> "vault import has not confirmed persistence"
        errorCode.startsWith("NEWER_VAULT_REVISION") -> "a newer session revision is in the vault"
        errorCode.startsWith("HTTP_") && errorCode.substringAfter('_').all(Char::isDigit) ->
            "receiver error ${errorCode.substringAfter('_')}"
        else -> "sync needs attention"
    }
    return "$persisted imported · $received received · $pending waiting · " +
        "$superseded newer in vault · $failed need attention\n" +
        "Last success: $lastSuccess · Last error: $lastError"
}
private fun timestamp(value: Long): String = Instant.ofEpochMilli(value).toString()
private fun stableUuid(value: String): String = UUID.nameUUIDFromBytes(value.toByteArray(Charsets.UTF_8)).toString()
internal fun buildIngestPayload(record: JSONObject, runId: String, chunkId: String,
    syncedAt: String, appVersion: String): JSONObject {
    val payload = JSONObject()
        .put("contract_version", "1")
        .put("app_version", appVersion)
        .put("device", "librefit")
        .put("synced_at", syncedAt)
        .put("run_id", runId)
        .put("chunk_index", 0)
        .put("chunk_count", 1)
        .put("chunk_id", chunkId)
        .put("read_families", JSONArray())
        .put("source_contract", SOURCE_CONTRACT)
        .put("source_contract_version", 1)
        .put("training_sessions", JSONArray().put(record))
    payload.put("payload_sha256", payloadSha256(payload))
    return payload
}

internal fun payloadSha256(payloadWithoutHash: JSONObject): String = sha256(canonicalJson(payloadWithoutHash))

private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }

private fun canonicalJson(value: JSONObject): String = value.keys().asSequence().toList().sorted()
    .joinToString(prefix = "{", postfix = "}") { key ->
        "${JSONObject.quote(key)}:${canonicalValue(value.get(key))}"
    }

private fun canonicalValue(value: Any?): String = when (value) {
    null, JSONObject.NULL -> "null"
    is JSONObject -> canonicalJson(value)
    is JSONArray -> (0 until value.length()).joinToString(prefix = "[", postfix = "]") {
        canonicalValue(value.get(it))
    }
    is String -> JSONObject.quote(value)
    is Number -> JSONObject.numberToString(value)
    is Boolean -> value.toString()
    else -> JSONObject.quote(value.toString())
}

private fun kotlinx.coroutines.CoroutineScope.launchOnIo(block: suspend () -> Unit) {
    launch(Dispatchers.IO) { block() }
}
