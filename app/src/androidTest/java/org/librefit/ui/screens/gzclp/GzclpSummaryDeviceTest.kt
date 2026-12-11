/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.librefit.ui.screens.gzclp

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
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

    @Test fun summaryShowsFormattedFixtureAndOnlyValidPerformedVolume() {
        val lb = WeightUnit.LB
        val ninety = GzclpWeights.toGrams(90.0, lb)
        val sixtySevenAndHalf = GzclpWeights.toGrams(67.5, lb)
        val sets = listOf(
            set(position = 0, reps = 8, grams = ninety),
            set(position = 1, reps = 8, grams = ninety),
            set(position = 2, reps = 5, grams = sixtySevenAndHalf),
            set(position = 3, reps = 5, grams = GzclpWeights.toGrams(45.0, lb), warmup = true),
            set(position = 4, reps = 0, grams = 0),
            set(position = 5, reps = 8, grams = GzclpWeights.toGrams(100.0, lb), completed = false),
        )
        val details = GzclpSessionWithDetails(
            session = GzclpSessionEntity(
                id = 1,
                workoutIndex = 0,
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
                    recommendedGrams = ninety,
                    targetSets = 5,
                    targetReps = 3,
                    progressionReason = "Progression available",
                    nextRecommendedGrams = ninety,
                    nextStage = "FIRST",
                ),
                sets = sets,
            )),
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
}
