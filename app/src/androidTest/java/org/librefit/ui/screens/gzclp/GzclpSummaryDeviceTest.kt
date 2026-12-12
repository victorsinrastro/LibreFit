/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.librefit.ui.screens.gzclp

import android.view.KeyEvent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.librefit.db.entity.GzclpExerciseWithSets
import org.librefit.db.entity.GzclpProgramEntity
import org.librefit.db.entity.GzclpSessionEntity
import org.librefit.db.entity.GzclpSessionExerciseEntity
import org.librefit.db.entity.GzclpSessionWithDetails
import org.librefit.db.entity.GzclpSetEntity
import org.librefit.gzclp.domain.GzclpWeights
import org.librefit.gzclp.domain.WeightUnit

@RunWith(AndroidJUnit4::class)
class GzclpSummaryDeviceTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun historyEntryBackAndDoneReturnToHistoryWithoutSaving() {
        val details = summaryDetails()
        val savedSnapshot = details.copy(
            session = details.session.copy(),
            exercises = details.exercises.map { exercise ->
                exercise.copy(
                    exercise = exercise.exercise.copy(),
                    sets = exercise.sets.map { it.copy() },
                )
            },
        )
        var returnCalls = 0
        var saveCalls = 0

        composeRule.setContent {
            MaterialTheme {
                HistoryEntryTestHost(
                    details = details,
                    onSaveSet = { saveCalls++ },
                    onReturn = { returnCalls++ },
                )
            }
        }

        composeRule.onNodeWithContentDescription("Open A1 workout history").performClick()
        composeRule.onNodeWithText("Workout A1 complete").fetchSemanticsNode()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        composeRule.onNodeWithText("Workout history").fetchSemanticsNode()

        composeRule.onNodeWithContentDescription("Open A1 workout history").performClick()
        composeRule.onNodeWithText("Done").performClick()
        composeRule.onNodeWithText("Workout history").fetchSemanticsNode()

        composeRule.runOnIdle {
            assertEquals(2, returnCalls)
            assertEquals(0, saveCalls)
            assertEquals(savedSnapshot, details)
        }
    }

    @Test fun summaryShowsFormattedFixtureAndOnlyValidPerformedVolume() {
        val lb = WeightUnit.LB
        val ninety = GzclpWeights.toGrams(90.0, lb)
        val sixtySevenAndHalf = GzclpWeights.toGrams(67.5, lb)
        val details = summaryDetails(
            unit = lb,
            sets = listOf(
                set(position = 0, reps = 8, grams = ninety),
                set(position = 1, reps = 8, grams = ninety),
                set(position = 2, reps = 5, grams = sixtySevenAndHalf),
                set(position = 3, reps = 5, grams = GzclpWeights.toGrams(45.0, lb), warmup = true),
                set(position = 4, reps = 0, grams = 0),
                set(position = 5, reps = 8, grams = GzclpWeights.toGrams(100.0, lb), completed = false),
            ),
        )

        composeRule.setContent {
            MaterialTheme {
                SessionSummary(
                    details = details,
                    program = GzclpProgramEntity(unit = lb.name),
                    history = emptyList(),
                    onBack = {},
                    onSaveSet = {},
                    onReviewProgress = {},
                )
            }
        }

        composeRule.onNodeWithText("1 exercises · 1 min · 1777.5 lb volume").assertExists()
        composeRule.onNodeWithText("Next: 5×3+ at 90 lb").assertExists()
        composeRule.onAllNodesWithText("89.999", substring = true).assertCountEquals(0)

        composeRule.onNodeWithText("View recorded sets").performClick()
        composeRule.onNodeWithText("Set 1: 8 × 90 lb").assertExists()
        composeRule.onNodeWithText("Set 2: 8 × 90 lb").assertExists()
        composeRule.onNodeWithText("Set 3: 5 × 67.5 lb").assertExists()
        composeRule.onNodeWithText("Warm-up: 5 × 45 lb").assertExists()
    }

    private fun set(
        position: Int,
        reps: Int,
        grams: Long,
        warmup: Boolean = false,
        completed: Boolean = true,
    ) = GzclpSetEntity(
        sessionExerciseId = 1,
        position = position,
        targetReps = reps,
        actualReps = reps,
        targetGrams = grams,
        actualGrams = grams,
        completed = completed,
        warmup = warmup,
    )

    @Composable
    private fun HistoryEntryTestHost(
        details: GzclpSessionWithDetails,
        onSaveSet: (GzclpSetEntity) -> Unit,
        onReturn: () -> Unit,
    ) {
        var selected by remember { mutableStateOf(false) }
        if (selected) {
            SessionSummary(
                details = details,
                program = GzclpProgramEntity(unit = WeightUnit.KG.name),
                history = emptyList(),
                onBack = {
                    selected = false
                    onReturn()
                },
                onSaveSet = onSaveSet,
                onReviewProgress = {},
            )
        } else {
            val olderSession = details.session.copy(
                id = 2,
                workoutIndex = 1,
                startedAt = 500,
                finishedAt = 60_500,
            )
            History(listOf(olderSession, details.session), onOpen = { id ->
                selected = id == details.session.id
            })
        }
    }

    private fun summaryDetails(
        unit: WeightUnit = WeightUnit.KG,
        sets: List<GzclpSetEntity> = emptyList(),
    ) = GzclpSessionWithDetails(
        session = GzclpSessionEntity(
            id = 1,
            workoutIndex = 0,
            status = "COMPLETED",
            startedAt = 1_000,
            finishedAt = 61_000,
            activeElapsedMillis = 60_000,
        ),
        exercises = listOf(GzclpExerciseWithSets(
            exercise = GzclpSessionExerciseEntity(
                id = 1,
                sessionId = 1,
                templateId = "squat-t1",
                progressionKey = "squat:T1",
                exerciseId = "squat",
                exerciseName = "Squat",
                tier = "T1",
                stage = "FIRST",
                position = 0,
                recommendedGrams = GzclpWeights.toGrams(90.0, unit),
                targetSets = 5,
                targetReps = 3,
                progressionReason = "Progression available",
                nextRecommendedGrams = GzclpWeights.toGrams(90.0, unit),
                nextStage = "FIRST",
            ),
            sets = sets,
        )),
    )
}
