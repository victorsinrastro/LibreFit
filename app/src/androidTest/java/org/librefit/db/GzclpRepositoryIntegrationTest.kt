package org.librefit.db

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.librefit.db.entity.GzclpProgramEntity
import org.librefit.db.entity.GzclpProgressEntity
import org.librefit.db.entity.GzclpTemplateExerciseEntity
import org.librefit.db.repository.GzclpRepository
import org.librefit.ui.screens.gzclp.defaultLifts

@RunWith(AndroidJUnit4::class)
class GzclpRepositoryIntegrationTest {
    @Test fun activeSessionPersistsAndFinishesExactlyOnce() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val repo = GzclpRepository(db, db.getGzclpDao())
            repo.configure(GzclpProgramEntity(), defaultLifts.map {
                GzclpTemplateExerciseEntity(it.templateId, it.workout, it.position, it.id,
                    it.name, it.tier, it.key)
            }, defaultLifts.distinctBy { it.key }.map {
                GzclpProgressEntity(it.key, it.id, it.tier, recommendedGrams = 60_000,
                    incrementGrams = 2_500)
            })
            val id = repo.startSession(0)
            val reopened = GzclpRepository(db, db.getGzclpDao())
            assertEquals(id, reopened.startSession(0))
            val active = reopened.activeSession.first()
            assertNotNull(active)
            active!!.exercises.flatMap { it.sets }.forEach { reopened.saveSet(it.copy(completed = true)) }
            assertTrue(reopened.finishSession(id))
            assertEquals(false, reopened.finishSession(id))
            assertEquals(1, db.getGzclpDao().program()?.nextWorkoutIndex)
            assertEquals(62_500L, db.getGzclpDao().progress("Barbell_Full_Squat:T1")?.recommendedGrams)
        } finally { db.close() }
    }

    @Test fun adjustedT1SchemePreservesCompletedWorkAndCarriesIntoFutureSessions() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val dao = db.getGzclpDao()
            val repo = GzclpRepository(db, dao)
            repo.configure(GzclpProgramEntity(), defaultLifts.map {
                GzclpTemplateExerciseEntity(it.templateId, it.workout, it.position, it.id,
                    it.name, it.tier, it.key)
            }, defaultLifts.distinctBy { it.key }.map {
                GzclpProgressEntity(it.key, it.id, it.tier, recommendedGrams = 60_000,
                    incrementGrams = 2_500)
            })
            val key = "Barbell_Full_Squat:T1"
            dao.upsertProgress(dao.progress(key)!!.copy(stage = "SECOND"))

            val sessionId = repo.startSession(0)
            val squat = repo.activeSession.first()!!.exercises.single { it.exercise.progressionKey == key }
            assertEquals(6, squat.exercise.targetSets)
            assertEquals(2, squat.exercise.targetReps)
            val completedBefore = squat.sets.sortedBy { it.position }.take(5).map { set ->
                set.copy(completed = true, actualReps = 3, actualGrams = 61_000)
                    .also { repo.saveSet(it) }
            }

            repo.adjustActiveLiftToFiveByThree(squat.exercise.id)
            val resumedRepo = GzclpRepository(db, dao)
            assertEquals(sessionId, resumedRepo.startSession(0))
            val adjusted = resumedRepo.activeSession.first()!!.exercises.single { it.exercise.progressionKey == key }
            assertEquals(5, adjusted.exercise.targetSets)
            assertEquals(3, adjusted.exercise.targetReps)
            assertTrue(adjusted.exercise.schemeCustomized)
            assertEquals(5, adjusted.sets.count { !it.warmup })
            assertEquals(completedBefore.map { it.id }.toSet(),
                adjusted.sets.filter { it.completed }.map { it.id }.toSet())
            assertTrue(adjusted.sets.filter { it.completed }.all {
                it.actualReps == 3 && it.actualGrams == 61_000L
            })
            assertEquals(completedBefore.associate { it.id to (it.targetReps to it.amrap) },
                adjusted.sets.filter { it.completed }.associate { it.id to (it.targetReps to it.amrap) })
            assertNull(adjusted.sets.firstOrNull { !it.warmup && it.position == 5 })

            val fifth = adjusted.sets.single { !it.warmup && it.position == 4 }
            resumedRepo.saveSet(fifth.copy(completed = true, actualReps = 3))
            assertTrue(resumedRepo.finishSession(sessionId))
            val progress = dao.progress(key)!!
            assertEquals("SECOND", progress.stage)
            assertEquals(63_500L, progress.recommendedGrams)
            assertEquals(5, progress.targetSetsOverride)
            assertEquals(3, progress.targetRepsOverride)

            dao.upsertProgram(dao.program()!!.copy(nextWorkoutIndex = 0))
            val futureId = resumedRepo.startSession(0)
            val future = resumedRepo.activeSession.first()!!.exercises.single { it.exercise.progressionKey == key }
            assertEquals(futureId, future.exercise.sessionId)
            assertEquals(5, future.exercise.targetSets)
            assertEquals(3, future.exercise.targetReps)
            assertEquals(5, future.sets.count { !it.warmup })
        } finally { db.close() }
    }
}
