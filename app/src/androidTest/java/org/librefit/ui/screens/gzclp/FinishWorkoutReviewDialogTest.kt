/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.librefit.ui.screens.gzclp

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FinishWorkoutReviewDialogTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun multipleExerciseWarningsRenderAsParagraphsOnScreen() {
        val warnings = listOf(
            "Squat: Prescribed reps were missed; use 6×2+ at the same weight.",
            "Bench Press: Prescribed reps were missed; use 3×8 at the same weight.",
        )
        val message = "Unfinished attempted exercises may move to a lower rep scheme. " +
            "Skip an exercise if it was not attempted.\n\n" + warnings.joinToString("\n\n")

        composeRule.setContent {
            MaterialTheme {
                FinishWorkoutReviewDialog(
                    allResolved = false,
                    exceptional = warnings,
                    onDismiss = {},
                    onFinish = {},
                    onKeepLogging = {},
                )
            }
        }

        composeRule.onNodeWithText("Finish with sets remaining?").fetchSemanticsNode()
        composeRule.onNodeWithText(message).assertTextEquals(message)
        composeRule.onNodeWithText("Keep logging").fetchSemanticsNode()
        composeRule.onNodeWithText("Finish workout").fetchSemanticsNode()
    }

    @Test
    fun finishAndKeepLoggingButtonsCallTheirOwnActions() {
        var finishCalls = 0
        var keepLoggingCalls = 0
        composeRule.setContent {
            MaterialTheme {
                FinishWorkoutReviewDialog(
                    allResolved = false,
                    exceptional = emptyList(),
                    onDismiss = {},
                    onFinish = { finishCalls++ },
                    onKeepLogging = { keepLoggingCalls++ },
                )
            }
        }

        composeRule.onNodeWithText("Keep logging").performClick()
        assertEquals(0, finishCalls)
        assertEquals(1, keepLoggingCalls)

        composeRule.onNodeWithText("Finish workout").performClick()
        assertEquals(1, finishCalls)
        assertEquals(1, keepLoggingCalls)
    }
}
