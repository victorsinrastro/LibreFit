/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.librefit.gzclp.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.Instant
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.librefit.db.entity.GzclpExerciseWithSets
import org.librefit.db.entity.GzclpSessionEntity
import org.librefit.db.entity.GzclpSessionWithDetails
import org.librefit.db.entity.GzclpSessionExerciseEntity
import org.librefit.db.entity.GzclpSetEntity
import org.librefit.db.entity.TrainingBlockEntity
import org.librefit.db.entity.TrainingEventEntity
import org.librefit.db.entity.TrainingPlanEntity
import org.librefit.db.entity.TrainingSyncStateEntity

@RunWith(AndroidJUnit4::class)
class TrainingSyncContractTest {
    @Test fun syncStatusIncludesLastSuccessAndSanitizedError() {
        val row = TrainingSyncStateEntity(sessionId = 1, sourceSessionId = UUID.randomUUID().toString(),
            revision = 2, snapshotHash = "a".repeat(64), payloadJson = null, runId = null,
            recordState = "COMPLETED", status = "FAILED", createdAtMillis = 1,
            updatedAtMillis = 200, lastSuccessAtMillis = 100, lastError = "NETWORK_ERROR")
        val status = trainingSyncStatusText(listOf(row))
        assertTrue(status.contains("Last success:"))
        assertTrue(status.contains("Last error: network error"))
        assertFalse(status.contains("NETWORK_ERROR"))
    }

    @Test fun restorePreservesMissingVaultIdentitiesAndAdvancesStaleDeletes() {
        val prior = TrainingSyncStateEntity(sessionId = 8, sourceSessionId = "remote-session",
            revision = 4, snapshotHash = "a".repeat(64), payloadJson = "{}", runId = "old-run",
            recordState = "COMPLETED", status = "PERSISTED", createdAtMillis = 1,
            updatedAtMillis = 2)
        val preserved = mergeOutboxAfterRestore(listOf(prior), emptyList(), emptyList(), 100, "0.4.1")
        assertEquals(1, preserved.size)
        assertTrue(preserved.single().sessionId < 0)
        assertEquals("PENDING", preserved.single().status)
        assertEquals("COMPLETED", preserved.single().recordState)

        val staleDelete = prior.copy(recordState = "DELETED", status = "SUPERSEDED",
            revision = 4, lastError = "NEWER_VAULT_REVISION:8")
        val retried = mergeOutboxAfterRestore(listOf(staleDelete), emptyList(), emptyList(), 100, "0.4.1").single()
        assertEquals(9, retried.revision)
        assertEquals("PENDING", retried.status)
        val restoredTombstone = JSONObject(retried.payloadJson!!).getJSONArray("training_sessions").getJSONObject(0)
        assertEquals("DELETED", restoredTombstone.getString("state"))
        assertEquals(9, restoredTombstone.getLong("revision"))

        val restoredOutbox = staleDelete.copy(status = "PERSISTED")
        val retriedSameSource = mergeOutboxAfterRestore(listOf(staleDelete), listOf(restoredOutbox),
            emptyList(), 100, "0.4.1").single()
        assertEquals(9, retriedSameSource.revision)
        assertEquals("PENDING", retriedSameSource.status)
    }

    @Test fun restoreReplaysSameSourceWhenVaultHasNewerTombstone() {
        val sourceId = "9b443f0c-6853-4fd7-bf16-2518556706c9"
        val priorTombstone = TrainingSyncStateEntity(sessionId = 42, sourceSessionId = sourceId,
            revision = 6, snapshotHash = "b".repeat(64), payloadJson = "{}", runId = "delete-run",
            recordState = "DELETED", status = "PERSISTED", createdAtMillis = 1,
            updatedAtMillis = 2)
        val restoredCompleted = priorTombstone.copy(revision = 5,
            snapshotHash = "a".repeat(64), payloadJson = "{\"old\":true}", runId = "old-run",
            recordState = "COMPLETED")
        val restoredSession = GzclpSessionEntity(id = 42, workoutIndex = 0, status = "COMPLETED",
            startedAt = 1_797_000_000_000L, finishedAt = 1_797_003_000_000L,
            syncId = sourceId)

        val merged = mergeOutboxAfterRestore(listOf(priorTombstone), listOf(restoredCompleted),
            listOf(restoredSession), 100, "0.4.1").single()

        assertEquals(6, merged.revision)
        assertEquals("COMPLETED", merged.recordState)
        assertEquals("LOCAL", merged.status)
        assertEquals("", merged.snapshotHash)
        assertEquals(7L, nextSessionRevision(merged.revision, 0, merged.lastError))
    }

    @Test fun restoreKeepsNewerVaultRevisionWhenBackupSnapshotMatches() {
        val sourceId = "9b443f0c-6853-4fd7-bf16-2518556706c9"
        val previouslySuperseded = TrainingSyncStateEntity(sessionId = 42, sourceSessionId = sourceId,
            revision = 6, snapshotHash = "a".repeat(64), payloadJson = "{}", runId = "old-run",
            recordState = "COMPLETED", status = "SUPERSEDED", createdAtMillis = 1,
            updatedAtMillis = 2, lastError = "NEWER_VAULT_REVISION:8")
        val restored = previouslySuperseded.copy(revision = 7, status = "PERSISTED", lastError = null)
        val session = GzclpSessionEntity(id = 42, workoutIndex = 0, status = "COMPLETED",
            startedAt = 1_797_000_000_000L, finishedAt = 1_797_003_000_000L,
            syncId = sourceId)

        val merged = mergeOutboxAfterRestore(listOf(previouslySuperseded), listOf(restored),
            listOf(session), 100, "0.4.1").single()

        assertEquals("LOCAL", merged.status)
        assertEquals("", merged.snapshotHash)
        assertEquals("NEWER_VAULT_REVISION:8", merged.lastError)
        assertEquals(9L, nextSessionRevision(merged.revision, 0, merged.lastError))
    }

    @Test fun restorePreservesActiveIdentityAnchorsAcrossRepeatedRestore() {
        val sourceId = "9b443f0c-6853-4fd7-bf16-2518556706c9"
        val activeAnchor = TrainingSyncStateEntity(sessionId = 42, sourceSessionId = sourceId,
            revision = 6, snapshotHash = "a".repeat(64), payloadJson = null, runId = null,
            recordState = "ACTIVE", status = "LOCAL", createdAtMillis = 1, updatedAtMillis = 2,
            lastError = "NEWER_VAULT_REVISION:8")
        val activeSession = GzclpSessionEntity(id = 42, workoutIndex = 0, status = "ACTIVE",
            startedAt = 1_797_000_000_000L, syncId = sourceId)

        val firstRestore = mergeOutboxAfterRestore(listOf(activeAnchor), listOf(activeAnchor),
            listOf(activeSession), 100, "0.4.1").single()
        val secondRestore = mergeOutboxAfterRestore(listOf(firstRestore), listOf(firstRestore),
            listOf(activeSession), 200, "0.4.1").single()

        assertEquals("ACTIVE", firstRestore.recordState)
        assertEquals("LOCAL", firstRestore.status)
        assertEquals("ACTIVE", secondRestore.recordState)
        assertEquals("LOCAL", secondRestore.status)
        assertEquals(6L, secondRestore.revision)
        assertEquals("NEWER_VAULT_REVISION:8", secondRestore.lastError)
    }

    @Test fun restoreWithoutBackupOutboxReconcilesRestoredCompletedIdentity() {
        val sourceId = "9b443f0c-6853-4fd7-bf16-2518556706c9"
        val completedSession = GzclpSessionEntity(id = 42, workoutIndex = 0,
            status = "COMPLETED", startedAt = 1_797_000_000_000L,
            finishedAt = 1_797_003_000_000L, syncId = sourceId)
        val staleCompleted = TrainingSyncStateEntity(sessionId = 42, sourceSessionId = sourceId,
            revision = 6, snapshotHash = "a".repeat(64), payloadJson = "{}", runId = "old-run",
            recordState = "COMPLETED", status = "SUPERSEDED", createdAtMillis = 1,
            updatedAtMillis = 2, lastError = "NEWER_VAULT_REVISION:8")
        val staleTombstone = staleCompleted.copy(recordState = "DELETED")
        val replayPending = staleCompleted.copy(status = "PENDING")

        listOf(staleCompleted, staleTombstone, replayPending).forEach { previous ->
            val merged = mergeOutboxAfterRestore(listOf(previous), emptyList(),
                listOf(completedSession), 100, "0.4.1").single()
            assertEquals("COMPLETED", merged.recordState)
            assertEquals("LOCAL", merged.status)
            assertEquals("", merged.snapshotHash)
            assertEquals(9L, nextSessionRevision(merged.revision, 0, merged.lastError))
        }
    }

    @Test fun sessionPayloadPreservesSetStateAndStripsFreeText() {
        val started = 1_797_000_000_000L
        val finished = started + 3_300_000L
        val session = GzclpSessionEntity(id = 42, workoutIndex = 0, status = "COMPLETED",
            startedAt = started, finishedAt = finished, activeElapsedMillis = 2_400_000,
            notes = "PRIVATE_SESSION_NOTE", timeZoneId = "America/Tijuana",
            syncId = "9b443f0c-6853-4fd7-bf16-2518556706c9", progressionApplied = true)
        val exercise = GzclpSessionExerciseEntity(id = 82, sessionId = 42, templateId = "a1_squat",
            progressionKey = "squat:T1", exerciseId = "Barbell_Full_Squat", exerciseName = "Squat",
            tier = "T1", stage = "FIRST", position = 0, recommendedGrams = 100_000,
            targetSets = 2, targetReps = 5, notes = "PRIVATE_EXERCISE_NOTE", cue = "PRIVATE_CUE",
            loadMeaning = "TOTAL_BARBELL", progressionReason = "PRIVATE_REASON", nextRecommendedGrams = 102_500)
        val completed = GzclpSetEntity(id = 501, sessionExerciseId = 82, position = 0,
            targetReps = 5, actualReps = 4, targetGrams = 100_000, actualGrams = 100_000,
            completed = true, amrap = true, rir = 1, createdAtMillis = started,
            completedAtMillis = started + 1_000, lastEditedAtMillis = started + 2_000)
        val omitted = GzclpSetEntity(id = 502, sessionExerciseId = 82, position = 1,
            targetReps = 5, targetGrams = 100_000, completed = false)
        val details = GzclpSessionWithDetails(session, listOf(GzclpExerciseWithSets(exercise,
            listOf(completed, omitted))))
        val block = TrainingBlockEntity(id = "block-1", programId = 1, startedAtMillis = started,
            firstWorkoutIndex = 0, rotationJson = "[0,1,2,3]",
            initialProgramJson = JSONObject().put("unit", "KG").put("daysPerWeek", 3)
                .put("autoRest", 1).put("cue", "PRIVATE_PROGRAM_CUE").toString())
        val plan = TrainingPlanEntity(id = "plan-1", blockId = "block-1", workoutIndex = 0,
            createdAtMillis = started, startedAtMillis = started, completedAtMillis = finished,
            sessionId = 42, status = "COMPLETED",
            templateSnapshotJson = JSONArray().put(JSONObject().put("id", "a1_squat")
                .put("workoutIndex", 0).put("position", 0).put("exerciseId", "Barbell_Full_Squat")
                .put("exerciseName", "Squat").put("tier", "T1").put("progressionKey", "squat:T1")
                .put("enabled", 1).put("cue", "PRIVATE_PLAN_CUE")).toString(),
            progressionSnapshotJson = JSONArray().put(JSONObject().put("progressionKey", "squat:T1")
                .put("exerciseId", "Barbell_Full_Squat").put("tier", "T1").put("stage", "FIRST")
                .put("recommendedGrams", 100_000).put("incrementGrams", 2_500)
                .put("cycleStartGrams", 100_000).put("pendingReset", 0)
                .put("targetSetsOverride", JSONObject.NULL).put("targetRepsOverride", JSONObject.NULL)
                .put("lastReason", "PRIVATE_PLAN_REASON")).toString())
        val event = TrainingEventEntity(id = "885cc1a3-1328-4a66-a23f-d2bc0381041f", kind = "SESSION_COMPLETED",
            subjectType = "gzclp_sessions", subjectId = "42", sessionId = 42,
            recordedAtMillis = finished, reason = "PRIVATE_EVENT_REASON")

        val record = sessionRecord(details, session.syncId!!, plan, block, "KG", listOf(event))
        record.put("revision", 7)
        val runId = "37a1c3c8-0c83-4fb1-a06b-9fcb0ed2d93a"
        val chunkId = "ef5f6293-74eb-4f7a-bd75-328a2af6d337"
        val syncedAt = "2026-12-12T12:00:00Z"
        val payload = buildIngestPayload(record, runId, chunkId, syncedAt, "0.4.1")
        val row = payload.getJSONArray("training_sessions").getJSONObject(0)
        val setRows = row.getJSONArray("exercises").getJSONObject(0).getJSONArray("sets")

        assertEquals("COMPLETED", row.getString("state"))
        assertEquals(session.syncId, row.getString("session_id"))
        assertEquals("2026-12-12T12:00:00Z", payload.getString("synced_at"))
        assertEquals(runId, payload.getString("run_id"))
        assertEquals(chunkId, payload.getString("chunk_id"))
        assertEquals(Instant.ofEpochMilli(started).toString(), row.getString("started_at_utc"))
        assertEquals(Instant.ofEpochMilli(finished).toString(), row.getString("finished_at_utc"))
        assertEquals(5L, nextSessionRevision(1L, 2L, "NEWER_VAULT_REVISION:4"))
        assertEquals(2L, nextSessionRevision(1L, 0L, null))
        assertEquals("America/Tijuana", row.getString("time_zone_id"))
        assertEquals(100_000, setRows.getJSONObject(0).getLong("actual_load_grams"))
        assertTrue(setRows.getJSONObject(1).isNull("actual_reps"))
        assertTrue(setRows.getJSONObject(1).isNull("actual_load_grams"))
        assertEquals("OMITTED", setRows.getJSONObject(1).getString("status"))
        assertEquals("America/Tijuana", row.getString("time_zone_id"))
        assertEquals("KG", row.getString("weight_unit"))
        val program = row.getJSONObject("block").getJSONObject("initial_program")
        assertEquals(setOf("unit", "days_per_week", "auto_rest"), program.keySet())
        assertEquals("KG", program.getString("unit"))
        assertTrue(program.getBoolean("auto_rest"))
        assertTrue(row.getJSONObject("plan").getJSONArray("template_snapshot")
            .getJSONObject(0).getBoolean("enabled"))
        assertFalse(row.getJSONObject("plan").getJSONArray("progression_snapshot")
            .getJSONObject(0).getBoolean("pending_reset"))
        assertEquals(setOf("id", "workout_index", "position", "exercise_id", "exercise_name",
            "tier", "progression_key", "enabled"),
            row.getJSONObject("plan").getJSONArray("template_snapshot").getJSONObject(0).keySet())
        assertEquals(setOf("progression_key", "exercise_id", "tier", "stage", "recommended_grams",
            "increment_grams", "cycle_start_grams", "pending_reset", "target_sets_override",
            "target_reps_override"),
            row.getJSONObject("plan").getJSONArray("progression_snapshot").getJSONObject(0).keySet())
        val unsignedPayload = JSONObject(payload.toString()).apply { remove("payload_sha256") }
        assertEquals(payloadSha256(unsignedPayload), payload.getString("payload_sha256"))
        assertEquals("2b183a9c87cb266ec9c72761625acc1c8e9b58979c4b61d4f383036921f18568",
            payload.getString("payload_sha256"))
        val json = payload.toString()
        listOf("PRIVATE_SESSION_NOTE", "PRIVATE_EXERCISE_NOTE", "PRIVATE_CUE", "PRIVATE_REASON",
            "PRIVATE_PROGRAM_CUE", "PRIVATE_PLAN_CUE", "PRIVATE_PLAN_REASON", "PRIVATE_EVENT_REASON")
            .forEach { assertFalse("$it must not be exported", json.contains(it)) }
    }

    private fun JSONObject.keySet(): Set<String> = keys().asSequence().toSet()
}
