/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.librefit.ui.screens.gzclp

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.librefit.db.entity.GzclpSetEntity
import org.librefit.gzclp.domain.GzclpWeights
import org.librefit.gzclp.domain.Plate
import org.librefit.gzclp.domain.PlateCalculator
import org.librefit.gzclp.domain.WeightUnit

@RunWith(AndroidJUnit4::class)
class FocusedSetRowTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun editedWarmupWeightIsSavedAndPlateCalculatorReopensFromIt() {
        val unit = WeightUnit.LB
        val bar = GzclpWeights.toGrams(45.0, unit)
        val tenPoundPlate = GzclpWeights.toGrams(10.0, unit)
        val inventory = listOf(Plate(tenPoundPlate, 4))
        val initial = GzclpSetEntity(
            id = 1,
            sessionExerciseId = 1,
            position = 0,
            targetReps = 5,
            actualReps = 5,
            targetGrams = GzclpWeights.toGrams(84.0, unit),
            actualGrams = GzclpWeights.toGrams(84.0, unit),
            warmup = true,
        )
        val savedSet = mutableStateOf(initial)
        val focusedLoad = mutableStateOf<Long?>(initial.actualGrams)
        val plateTarget = mutableStateOf<Long?>(null)
        val showingSet = mutableStateOf(true)

        composeRule.setContent {
            MaterialTheme {
                Column {
                    if (showingSet.value) {
                        FocusedSetRow(
                            set = savedSet.value,
                            label = "Warm-up W1",
                            unit = unit,
                            onSave = { savedSet.value = it },
                            onWeightChanged = { focusedLoad.value = it },
                            onComplete = {},
                        )
                    }
                    TextButton(onClick = {
                        showingSet.value = false
                        focusedLoad.value = null
                    }) { Text("Navigate away") }
                    TextButton(onClick = {
                        showingSet.value = true
                        focusedLoad.value = savedSet.value.actualGrams
                    }) { Text("Return") }
                    TextButton(
                        enabled = focusedLoad.value != null,
                        onClick = { plateTarget.value = focusedLoad.value },
                    ) { Text("Plates") }
                    TextButton(onClick = { plateTarget.value = null }) { Text("Close plates") }
                    plateTarget.value?.let { target ->
                        val loading = PlateCalculator.calculate(target, bar, inventory)
                        Text("Target ${GzclpWeights.fromGrams(target, unit)} lb")
                        Text("Actual ${GzclpWeights.fromGrams(loading.actualGrams, unit)} lb")
                    }
                }
            }
        }

        composeRule.onNodeWithText("Edit").performClick()
        val warmupWeightField = hasSetTextAction() and hasText("lb")
        composeRule.onNode(warmupWeightField).performTextClearance()
        composeRule.onNode(warmupWeightField).performTextInput("85")
        composeRule.waitForIdle()

        val editedGrams = GzclpWeights.toGrams(85.0, unit)
        assertEquals(editedGrams, savedSet.value.actualGrams)
        assertEquals(editedGrams, focusedLoad.value)

        composeRule.onNodeWithText("Plates").performClick()
        composeRule.onNodeWithText("Target 85.0 lb").assertExists()
        composeRule.onNodeWithText("Actual 85.0 lb").assertExists()

        composeRule.onNodeWithText("Close plates").performClick()
        composeRule.onNodeWithText("Navigate away").performClick()
        composeRule.onNodeWithText("Return").performClick()
        composeRule.onNodeWithText("Edit").performClick()
        composeRule.onNode(hasSetTextAction() and hasText("lb") and hasText("85"))
            .fetchSemanticsNode()
        composeRule.onNodeWithText("Plates").performClick()
        composeRule.onNodeWithText("Target 85.0 lb").assertExists()
        composeRule.onNodeWithText("Actual 85.0 lb").assertExists()
    }
}
