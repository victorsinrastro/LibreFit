/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.librefit.db

import android.net.Uri
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.librefit.db.entity.GzclpProgramEntity
import org.librefit.db.entity.GzclpProgressEntity
import org.librefit.db.entity.GzclpTemplateExerciseEntity
import org.librefit.db.repository.GzclpRepository
import org.librefit.gzclp.data.TrainingAnalysisExport
import org.librefit.gzclp.domain.CompletedSet
import org.librefit.gzclp.domain.PerformedVolume
import org.librefit.gzclp.domain.GzclpWeights
import org.librefit.gzclp.domain.WeightUnit
import org.librefit.ui.screens.gzclp.WorkoutSetFocus

@RunWith(AndroidJUnit4::class)
class GzclpWarmupPersistenceTest {
    private data class PersistenceFixture(
        val db: AppDatabase,
        val repository: GzclpRepository,
        val sessionId: Long,
        val exerciseId: Long
    )

    private fun withFixture(
        unit: WeightUnit = WeightUnit.KG,
        recommendedGrams: Long = 60_000,
        incrementGrams: Long = 5_000,
        barGrams: Long = if (unit == WeightUnit.KG) 20_000 else GzclpWeights.toGrams(45.0, WeightUnit.LB),
        plateInventory: String = if (unit == WeightUnit.KG) "20000:2,15000:2,10000:2,5000:2,2500:2,1250:2"
            else listOf(45.0, 35.0, 25.0, 10.0, 5.0, 2.5)
                .joinToString(",") { "${GzclpWeights.toGrams(it, WeightUnit.LB)}:2" },
        tier: String = "T1",
        block: suspend (PersistenceFixture) -> Unit
    ) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val repository = GzclpRepository(db, db.getGzclpDao())
        repository.configure(
            GzclpProgramEntity(unit = unit.name, barGrams = barGrams, plateInventory = plateInventory),
            listOf(GzclpTemplateExerciseEntity("a1-squat", 0, 0, "squat", "Squat", tier, "squat:$tier")),
            listOf(GzclpProgressEntity(
                "squat:$tier", "squat", tier,
                recommendedGrams = recommendedGrams,
                incrementGrams = incrementGrams
            ))
        )
        val sessionId = repository.startSession(0)
        val exerciseId = repository.getSession(sessionId)!!.exercises.single().exercise.id
        val fixture = PersistenceFixture(db, repository, sessionId, exerciseId)
        try { block(fixture) } finally { db.close() }
    }

    private suspend fun PersistenceFixture.exercise() =
        repository.getSession(sessionId)!!.exercises.single()

    @Test fun t1WeightChangeBeforeWarmupsPersistsAcrossPendingSets() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val repo = GzclpRepository(db, db.getGzclpDao())
            val lb = WeightUnit.LB
            val original = GzclpWeights.toGrams(165.0, lb)
            val chosen = GzclpWeights.toGrams(135.0, lb)
            repo.configure(GzclpProgramEntity(unit = lb.name),
                listOf(
                    GzclpTemplateExerciseEntity("a1-squat", 0, 0, "squat", "Squat", "T1", "squat:T1"),
                    GzclpTemplateExerciseEntity("a1-bench", 0, 1, "bench", "Bench", "T1", "bench:T1")),
                listOf(
                    GzclpProgressEntity("squat:T1", "squat", "T1", recommendedGrams = original, incrementGrams = 2_500),
                    GzclpProgressEntity("bench:T1", "bench", "T1", recommendedGrams = original, incrementGrams = 2_500)))
            val sessionId = repo.startSession(0)
            val squatId = repo.getSession(sessionId)!!.exercises.first { it.exercise.exerciseId == "squat" }.exercise.id
            repo.generateWarmups(squatId)
            val before = repo.getSession(sessionId)!!.exercises.first { it.exercise.id == squatId }
            val warmups = before.sets.filter { it.warmup }
            val first = before.sets.first { !it.warmup }
            repo.saveSet(first.copy(actualGrams = chosen))
            val edited = repo.getSession(sessionId)!!.exercises.first { it.exercise.id == squatId }
            assertEquals(warmups, edited.sets.filter { it.warmup })
            assertTrue(edited.sets.filter { !it.warmup }.all { !it.completed && it.actualGrams == chosen })
            repo.saveSet(edited.sets.first { it.id == first.id }.copy(completed = true, actualReps = 3))
            val resumed = repo.getSession(sessionId)!!.exercises
            val squat = resumed.first { it.exercise.id == squatId }
            assertEquals(chosen, squat.exercise.recommendedGrams)
            assertTrue(squat.sets.filter { !it.warmup && !it.completed }.all { it.actualGrams == chosen })
            assertEquals(original, resumed.first { it.exercise.exerciseId == "bench" }.sets.first { !it.warmup }.actualGrams)
        } finally { db.close() }
    }

    @Test fun t2WeightChangePersistsAfterCompletingFirstSet() = withFixture(
        unit = WeightUnit.LB,
        recommendedGrams = GzclpWeights.toGrams(90.0, WeightUnit.LB),
        tier = "T2"
    ) { fixture ->
        val chosen = GzclpWeights.toGrams(95.0, WeightUnit.LB)
        val working = fixture.exercise().sets.filterNot { it.warmup }.sortedBy { it.position }
        assertTrue(working.size >= 3)
        assertTrue(working.all { it.actualGrams == GzclpWeights.toGrams(90.0, WeightUnit.LB) })
        val first = working.first()
        fixture.repository.saveSet(first.copy(
            actualGrams = chosen, completed = true, actualReps = first.targetReps
        ))

        val resumed = fixture.exercise().sets.filterNot { it.warmup }.sortedBy { it.position }
        assertEquals(working.map { it.id }, resumed.map { it.id })
        val completed = resumed.first()
        assertTrue(completed.completed)
        assertTrue(resumed.drop(1).all { !it.completed })
        assertTrue(resumed.all { it.actualGrams == chosen && it.targetGrams == chosen })

        fixture.repository.saveSet(resumed[1].copy(actualGrams = first.actualGrams))
        val updated = fixture.exercise().sets.associateBy { it.id }
        assertEquals(completed, updated.getValue(completed.id))
        resumed.drop(1).forEach {
            val pending = updated.getValue(it.id)
            assertTrue(!pending.completed)
            assertEquals(first.actualGrams, pending.actualGrams)
            assertEquals(first.actualGrams, pending.targetGrams)
        }
    }

    @Test fun threeOfFiveThenSkipTwoPreservesT2AndProgression() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val archive = File(context.cacheDir, "gzclp-skip-${System.nanoTime()}.zip")
        try {
            val repo = GzclpRepository(db, db.getGzclpDao())
            val sessionId = startTwoExerciseSession(repo)
            val initial = repo.getSession(sessionId)!!.exercises
            val squat = initial.first { it.exercise.exerciseId == "squat" }
            val bench = initial.first { it.exercise.exerciseId == "bench" }
            val skippedSetIds = squat.sets.filter { !it.warmup && !it.completed }
                .drop(3).map { it.id }.toSet()
            assertEquals(2, skippedSetIds.size)
            assertEquals(5, squat.exercise.targetSets)
            squat.sets.filterNot { it.warmup }.take(3).forEach { repo.saveSet(it.copy(completed = true, actualReps = 3)) }
            val completedBeforeSkip = repo.getSession(sessionId)!!.exercises
                .first { it.exercise.id == squat.exercise.id }.sets.filter { !it.warmup && it.completed }
            assertEquals(3, completedBeforeSkip.size)
            assertTrue(completedBeforeSkip.all { it.actualReps == 3 && it.actualGrams == 60_000L })
            repo.skipPendingWorkingSets(squat.exercise.id)
            val reopenedRepo = GzclpRepository(db, db.getGzclpDao())
            assertEquals(sessionId, reopenedRepo.startSession(0))
            val resumedSession = reopenedRepo.getSession(sessionId)!!
            val resumed = resumedSession.exercises
            val resumedSquat = resumed.first { it.exercise.id == squat.exercise.id }
            assertEquals("ACTIVE", resumedSession.session.status)
            assertEquals(5, resumedSquat.exercise.targetSets)
            assertEquals(completedBeforeSkip,
                resumedSquat.sets.filter { !it.warmup && it.completed })
            assertEquals(0, resumedSquat.sets.count { !it.warmup && !it.completed })
            assertEquals(completedBeforeSkip.map { it.id }.toSet(),
                resumedSquat.sets.filter { !it.warmup }.map { it.id }.toSet())
            assertEquals(bench.sets.map { it.id }, resumed.first { it.exercise.id == bench.exercise.id }.sets.map { it.id })

            val events = db.getTrainingDataDao().eventsForSession(sessionId)
            val skippedEvents = events.filter { it.kind == "WORK_SET_SKIPPED" }
            assertEquals(skippedSetIds, skippedEvents.map { it.subjectId.toLong() }.toSet())
            assertTrue(skippedEvents.all { event ->
                val before = event.beforeJson?.let(::JSONObject) ?: return@all false
                before.optInt("warmup") == 0 && before.optInt("completed") == 0 &&
                    event.afterJson == null && event.reason == "User skipped pending working sets"
            })
            assertTrue(events.none { event ->
                event.subjectId.toLongOrNull()?.let { it in skippedSetIds } == true &&
                    event.kind == "SET_COMPLETED"
            })

            assertTrue(reopenedRepo.finishSession(sessionId))
            val finished = reopenedRepo.getSession(sessionId)!!.exercises.first { it.exercise.id == squat.exercise.id }
            assertTrue(finished.exercise.progressionReason.contains("Partial exercise"))
            assertEquals(60_000, db.getGzclpDao().progress("squat:T1")!!.recommendedGrams)
            assertEquals("FIRST", db.getGzclpDao().progress("squat:T1")!!.stage)
            assertEquals(3, finished.sets.count { !it.warmup && it.completed })
            assertEquals(540.0, PerformedVolume.inUnit(finished.sets.map {
                CompletedSet(it.actualReps, it.actualGrams, it.warmup, it.completed, it.position)
            }, WeightUnit.KG), 0.0)
            TrainingAnalysisExport(context, db).export(Uri.fromFile(archive))
            ZipFile(archive).use { zip ->
                val exportedSets = zip.getInputStream(zip.getEntry("raw/gzclp_sets.jsonl"))
                    .bufferedReader().readLines().map(::JSONObject)
                    .filter { it.getLong("sessionExerciseId") == squat.exercise.id }
                assertEquals(completedBeforeSkip.map { it.id }.toSet(),
                    exportedSets.map { it.getLong("id") }.toSet())
                assertTrue(exportedSets.all {
                    it.getInt("completed") == 1 && it.getInt("warmup") == 0
                })
                val exportedSkips = zip.getInputStream(zip.getEntry("raw/training_events.jsonl"))
                    .bufferedReader().readLines().map(::JSONObject)
                    .filter { it.getString("kind") == "WORK_SET_SKIPPED" }
                assertEquals(skippedSetIds,
                    exportedSkips.map { it.getString("subjectId").toLong() }.toSet())
                val metrics = zip.getInputStream(zip.getEntry("derived/session_metrics.csv"))
                    .bufferedReader().readText()
                assertTrue(metrics.contains("\"$sessionId\",\"3\",\"540000\""))
            }
        } finally { db.close(); archive.delete() }
    }

    @Test fun activeSessionResumesWithoutDuplicationOrCompletion() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val repo = GzclpRepository(db, db.getGzclpDao())
            repo.configure(GzclpProgramEntity(),
                listOf(GzclpTemplateExerciseEntity("a1-squat", 0, 0, "squat", "Squat", "T1", "squat:T1")),
                listOf(GzclpProgressEntity("squat:T1", "squat", "T1", recommendedGrams = 60_000,
                    incrementGrams = 5_000)))
            val sessionId = repo.startSession(0)
            val first = repo.getSession(sessionId)!!.exercises.single().sets.first()
            repo.saveSet(first.copy(completed = true, actualReps = 3, actualGrams = 55_000))
            // Leaving the screen makes no repository mutation. Starting again returns the active session.
            assertEquals(sessionId, repo.startSession(0))
            val resumed = repo.getSession(sessionId)!!
            assertEquals("ACTIVE", resumed.session.status)
            assertTrue(!resumed.session.progressionApplied)
            assertEquals(55_000, resumed.exercises.single().sets.first { it.id == first.id }.actualGrams)
            assertTrue(resumed.exercises.single().sets.first { it.id == first.id }.completed)
        } finally { db.close() }
    }

    @Test fun sessionTimerPersistsPauseResolveAndFinishWithoutCountingDays() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val repo = GzclpRepository(db, db.getGzclpDao())
            repo.configure(GzclpProgramEntity(),
                listOf(GzclpTemplateExerciseEntity("a1-squat", 0, 0, "squat", "Squat", "T1", "squat:T1")),
                listOf(GzclpProgressEntity("squat:T1", "squat", "T1", recommendedGrams = 60_000,
                    incrementGrams = 5_000)))
            val id = repo.startSession(0)
            val started = repo.getSession(id)!!.session.startedAt
            repo.pauseSessionTimer(id, started + 30 * 60_000L)
            assertEquals(30 * 60_000L, repo.getSession(id)!!.session.activeElapsedMillis)
            repo.resumeSessionTimer(id, started + 4 * 86_400_000L)
            repo.pauseSessionTimer(id, started + 4 * 86_400_000L + 15 * 60_000L)
            assertEquals(45 * 60_000L, repo.getSession(id)!!.session.activeElapsedMillis)
            repo.resolveSessionTimer(id, 40)
            assertEquals(40 * 60_000L, repo.getSession(id)!!.session.activeElapsedMillis)
            // Simulate a pre-migration active session whose duration cannot be inferred.
            db.getGzclpDao().upsertSession(repo.getSession(id)!!.session.copy(
                activeElapsedMillis = null, activeSinceMillis = null))
            repo.resolveSessionTimer(id, 12)
            assertEquals(12 * 60_000L, repo.getSession(id)!!.session.activeElapsedMillis)
            repo.finishSession(id)
            assertEquals(12 * 60_000L, repo.getSession(id)!!.session.activeElapsedMillis)
        } finally { db.close() }
    }

    @Test fun poundWorkingWeightsSurviveRoomSaveAndReload() = withFixture(
        unit = WeightUnit.LB,
        recommendedGrams = GzclpWeights.toGrams(90.0, WeightUnit.LB),
        incrementGrams = GzclpWeights.toGrams(5.0, WeightUnit.LB)
    ) { fixture ->
        val lb = WeightUnit.LB
        val repo = fixture.repository
        val set = fixture.exercise().sets.first { !it.warmup }
        listOf(90.0, 67.5).forEach { pounds ->
            repeat(3) {
                val current = fixture.exercise().sets.first { it.id == set.id }
                repo.saveSet(current.copy(actualGrams = GzclpWeights.toGrams(pounds, lb)))
                val recovered = fixture.exercise().sets.first { it.id == set.id }
                assertEquals(GzclpWeights.toGrams(pounds, lb), recovered.actualGrams)
                assertEquals(pounds, GzclpWeights.fromGrams(recovered.actualGrams, lb), 0.0)
            }
        }
    }

    @Test fun poundWarmupsAreRoundedAndPersistedWithTheConfiguredInventory() = withFixture(
        unit = WeightUnit.LB,
        recommendedGrams = GzclpWeights.toGrams(165.0, WeightUnit.LB),
        incrementGrams = GzclpWeights.toGrams(5.0, WeightUnit.LB)
    ) { fixture ->
        val lb = WeightUnit.LB
        fixture.repository.generateWarmups(fixture.exerciseId)

        val warmups = fixture.exercise().sets.filter { it.warmup }.sortedBy { it.position }
        val pounds = warmups.map { GzclpWeights.fromGrams(it.actualGrams, lb) }
        assertTrue(warmups.isNotEmpty())
        assertEquals(65.0, pounds[1], 0.0)
        assertTrue(pounds.all { it % 5.0 == 0.0 })
        assertTrue(warmups.all { it.actualGrams == it.targetGrams })
    }

    private suspend fun startTwoExerciseSession(repo: GzclpRepository): Long {
        repo.configure(GzclpProgramEntity(),
            listOf(
                GzclpTemplateExerciseEntity("a1-squat", 0, 0, "squat", "Squat", "T1", "squat:T1"),
                GzclpTemplateExerciseEntity("a1-bench", 0, 1, "bench", "Bench", "T2", "bench:T2")),
            listOf(
                GzclpProgressEntity("squat:T1", "squat", "T1", recommendedGrams = 60_000, incrementGrams = 5_000),
                GzclpProgressEntity("bench:T2", "bench", "T2", recommendedGrams = 40_000, incrementGrams = 2_500)))
        return repo.startSession(0)
    }

    @Test fun skippingPendingWarmupsFocusesWorkAndPreservesRestOfSession() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val dao = db.getGzclpDao()
            val repo = GzclpRepository(db, dao)
            val sessionId = startTwoExerciseSession(repo)
            val exercises = repo.getSession(sessionId)!!.exercises
            val exerciseId = exercises.single { it.exercise.exerciseId == "squat" }.exercise.id
            exercises.forEach { repo.generateWarmups(it.exercise.id) }
            val squat = repo.getSession(sessionId)!!.exercises.single { it.exercise.id == exerciseId }
            repo.saveSet(squat.sets.first { it.warmup }.copy(completed = true))

            val before = repo.getSession(sessionId)!!
            val selected = before.exercises.single { it.exercise.id == exerciseId }
            assertEquals(1, selected.sets.count { it.warmup && it.completed })
            val other = before.exercises.single { it.exercise.id != exerciseId }
            assertTrue(other.sets.any { it.warmup && !it.completed })
            val pendingWarmups = selected.sets.filter { it.warmup && !it.completed }.map { it.id }.toSet()
            assertTrue(pendingWarmups.size > 1)
            assertTrue(WorkoutSetFocus(selected).nextSet?.id in pendingWarmups)
            val firstWork = selected.sets.filter { !it.warmup && !it.completed }.minBy { it.position }
            val progress = dao.observeProgress().first()

            repo.skipPendingWarmups(exerciseId)

            val reopened = GzclpRepository(db, dao)
            assertEquals(sessionId, reopened.startSession(0))
            val resumed = reopened.getSession(sessionId)!!
            val updated = resumed.exercises.single { it.exercise.id == exerciseId }
            assertEquals(firstWork, WorkoutSetFocus(updated).nextSet)
            assertEquals(selected.copy(sets = selected.sets.filterNot { it.id in pendingWarmups }), updated)
            assertEquals(other, resumed.exercises.single { it.exercise.id != exerciseId })
            assertEquals(before.session, resumed.session)
            assertEquals(progress, dao.observeProgress().first())

            val skipEvents = db.getTrainingDataDao().eventsForSession(sessionId)
                .filter { it.kind == "WARMUP_SKIPPED" }
            assertEquals(pendingWarmups.size, skipEvents.size)
            assertEquals(pendingWarmups, skipEvents.map { it.subjectId.toLong() }.toSet())
            assertTrue(skipEvents.all { event ->
                val beforeJson = event.beforeJson?.let(::JSONObject) ?: return@all false
                beforeJson.optInt("warmup") == 1 && beforeJson.optInt("completed") == 0 &&
                    event.afterJson == null && event.reason == "User skipped pending warm-up prescriptions"
            })
        } finally { db.close() }
    }

    @Test fun explicitRegenerationKeepsCompletedWarmupsAndWorkingSets() = withFixture { fixture ->
        val repo = fixture.repository
        val exerciseId = fixture.exerciseId
        repo.generateWarmups(exerciseId)
        val original = fixture.exercise().sets
        val completed = original.first { it.warmup }.copy(completed = true, actualReps = 8,
            actualGrams = 22_500)
        repo.saveSet(completed)
        val workingIds = original.filterNot { it.warmup }.map { it.id }
        repo.generateWarmups(exerciseId, replacePending = true)
        val regenerated = fixture.exercise().sets
        val kept = regenerated.first { it.id == completed.id }
        assertEquals(completed, kept.copy(completedAtMillis = null, lastEditedAtMillis = null))
        assertTrue(kept.completedAtMillis != null)
        assertEquals(workingIds, regenerated.filterNot { it.warmup }.map { it.id })
        assertTrue(regenerated.filter { it.warmup && !it.completed }.none { it.id in original.map { old -> old.id } })
    }

    @Test fun repeatedGenerationPreservesLoggedAndManualWarmups() = withFixture { fixture ->
        val repo = fixture.repository
        val exerciseId = fixture.exerciseId
        repo.generateWarmups(exerciseId)
        val first = fixture.exercise().sets.filter { it.warmup }
        assertTrue(first.isNotEmpty())
        val edited = first.first().copy(completed = true, actualReps = 7, actualGrams = 22_500)
        repo.saveSet(edited)
        repo.generateWarmups(exerciseId)
        val second = fixture.exercise().sets.filter { it.warmup }
        assertEquals(first.size, second.size)
        val kept = second.first { it.id == edited.id }
        assertEquals(edited, kept.copy(completedAtMillis = null, lastEditedAtMillis = null))
        assertTrue(kept.completedAtMillis != null)
        assertEquals(first.map { it.id }.toSet(), second.map { it.id }.toSet())

        // A user-created warm-up must also block replacement of the existing warm-up sequence.
        repo.saveSet(first.last().copy(id = 0, position = -1, actualReps = 3,
            actualGrams = 30_000, targetGrams = 30_000))
        val before = fixture.exercise().sets.filter { it.warmup }
        repo.generateWarmups(exerciseId)
        val after = fixture.exercise().sets.filter { it.warmup }
        assertEquals(before.toSet(), after.toSet())
    }
}
