package org.librefit.db

import android.net.Uri
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.librefit.db.entity.GzclpProgramEntity
import org.librefit.db.entity.GzclpProgressEntity
import org.librefit.db.entity.GzclpTemplateExerciseEntity
import org.librefit.db.entity.TrainingSyncStateEntity
import org.librefit.db.repository.GzclpRepository
import org.librefit.gzclp.data.TrainingBackup

@RunWith(AndroidJUnit4::class)
class TrainingBackupTest {
    @Test fun finishedWorkoutAndNextPrescriptionSurviveRestore() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val file = java.io.File(context.cacheDir, "training-backup-session.json")
        try {
            val repo = GzclpRepository(database, database.getGzclpDao())
            repo.configure(GzclpProgramEntity(),
                listOf(GzclpTemplateExerciseEntity("a1-squat", 0, 0, "squat", "Squat", "T1", "squat:T1")),
                listOf(GzclpProgressEntity("squat:T1", "squat", "T1", recommendedGrams = 60_000,
                    incrementGrams = 5_000, targetSetsOverride = 4, targetRepsOverride = 4)))
            val id = repo.startSession(0)
            repo.getSession(id)!!.exercises.single().sets.forEach { repo.saveSet(it.copy(completed = true)) }
            assertTrue(repo.finishSession(id))
            val syncState = TrainingSyncStateEntity(sessionId = id,
                sourceSessionId = "9b443f0c-6853-4fd7-bf16-2518556706c9", revision = 8,
                snapshotHash = "a".repeat(64),
                payloadJson = "{\"chunk_id\":\"stable-chunk\",\"synced_at\":\"2026-12-12T12:00:00Z\"}",
                runId = "dc67a3ca-60d5-3a67-b1f1-c5030cabf6c2", recordState = "COMPLETED",
                status = "PENDING", createdAtMillis = 1_797_000_000_000L,
                updatedAtMillis = 1_797_000_000_100L)
            database.getTrainingDataDao().upsertSyncState(syncState)
            val backup = TrainingBackup(context, database)
            val uri = Uri.fromFile(file)
            backup.export(uri)
            val document = backup.read(uri)
            assertEquals(12, JSONObject(document).getInt("roomVersion"))
            assertEquals(1, JSONObject(document).getJSONObject("tables")
                .getJSONArray("training_sync_state").length())
            val before = repo.getSession(id)!!
            val next = database.getGzclpDao().progress("squat:T1")!!.recommendedGrams
            database.getGzclpDao().upsertProgram(GzclpProgramEntity(nextWorkoutIndex = 0))
            database.getGzclpDao().upsertProgress(GzclpProgressEntity("squat:T1", "squat", "T1",
                recommendedGrams = 1_000, incrementGrams = 1_000))
            val rollbackSurvivor = syncState.copy(sessionId = id + 100,
                sourceSessionId = "restore-rollback-survivor")
            database.getTrainingDataDao().upsertSyncState(rollbackSurvivor)
            val failedMerge = runCatching {
                backup.restore(document) { _, _, _ -> error("synthetic outbox merge failure") }
            }
            assertTrue(failedMerge.isFailure)
            assertEquals(rollbackSurvivor,
                database.getTrainingDataDao().syncState(rollbackSurvivor.sessionId))
            backup.restore(document)
            assertEquals(1, database.getGzclpDao().program()!!.nextWorkoutIndex)
            assertEquals(next, database.getGzclpDao().progress("squat:T1")!!.recommendedGrams)
            assertEquals(4, database.getGzclpDao().progress("squat:T1")!!.targetSetsOverride)
            assertEquals(4, database.getGzclpDao().progress("squat:T1")!!.targetRepsOverride)
            assertEquals(before, repo.getSession(id))
            assertEquals(syncState, database.getTrainingDataDao().syncState(id))
            val staleWorkerTimestamp = syncState.updatedAtMillis
            database.getTrainingDataDao().resetSyncStatesForReplay(staleWorkerTimestamp)
            assertEquals(0, database.getTrainingDataDao().updateSyncStateIfCurrent(
                id, syncState.revision, staleWorkerTimestamp, "PERSISTED", 1, 0,
                staleWorkerTimestamp + 1, staleWorkerTimestamp + 1, null))
            assertEquals("PENDING", database.getTrainingDataDao().syncState(id)!!.status)
            assertTrue(database.getTrainingDataDao().syncState(id)!!.updatedAtMillis > staleWorkerTimestamp)
            assertEquals(1, database.getTrainingDataDao().currentBlock()!!.programId)
            assertEquals(1, database.getTrainingDataDao().readyPlan()!!.workoutIndex)
            assertTrue(database.getTrainingDataDao().eventsForSession(id).any { it.kind == "SESSION_COMPLETED" })

            val legacy = JSONObject(document).put("roomVersion", 10)
            val legacyTables = legacy.getJSONObject("tables")
            val oldProgress = legacyTables.getJSONArray("gzclp_progress")
            for (index in 0 until oldProgress.length()) {
                oldProgress.getJSONObject(index).remove("targetSetsOverride")
                oldProgress.getJSONObject(index).remove("targetRepsOverride")
            }
            val oldExercises = legacyTables.getJSONArray("gzclp_session_exercises")
            for (index in 0 until oldExercises.length()) {
                oldExercises.getJSONObject(index).remove("schemeCustomized")
            }
            val freshDatabase = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
            try {
                TrainingBackup(context, freshDatabase).restore(legacy.toString())
                assertNull(freshDatabase.getGzclpDao().progress("squat:T1")!!.targetSetsOverride)
                assertNull(freshDatabase.getGzclpDao().progress("squat:T1")!!.targetRepsOverride)
                assertTrue(freshDatabase.getGzclpDao().session(id)!!.exercises.all {
                    !it.exercise.schemeCustomized
                })
            } finally { freshDatabase.close() }
        } finally { database.close(); file.delete() }
    }

    @Test fun roundTripAndRejectedImportPreserveProgram() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val file = java.io.File(context.cacheDir, "training-backup-test.json")
        try {
            database.getGzclpDao().upsertProgram(GzclpProgramEntity(nextWorkoutIndex = 2))
            val backup = TrainingBackup(context, database)
            val uri = Uri.fromFile(file)
            backup.export(uri)
            val document = backup.read(uri)
            assertTrue(backup.preview(document).contains("completed GZCLP workouts"))
            database.getGzclpDao().upsertProgram(GzclpProgramEntity(nextWorkoutIndex = 0))
            backup.restore(document)
            assertEquals(2, database.getGzclpDao().program()?.nextWorkoutIndex)
            runCatching { backup.restore("{\"format\":\"invalid\"}") }
            assertEquals(2, database.getGzclpDao().program()?.nextWorkoutIndex)
        } finally {
            database.close()
            file.delete()
        }
    }
}
