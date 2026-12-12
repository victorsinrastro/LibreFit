package org.librefit.gzclp.domain

import org.junit.Assert.*
import org.junit.Test

class GzclpEngineTest {
    private fun progress(tier: Tier, stage: Stage = Stage.FIRST, load: Long = 60_000) =
        LiftProgress("squat", tier, stage, load, 2_500)
    private fun sets(count: Int, reps: Int, load: Long = 60_000) =
        List(count) { CompletedSet(reps, load) }

    @Test fun t1SuccessAndFailures() {
        val first = progress(Tier.T1)
        assertEquals(62_500, GzclpEngine.evaluate(first, sets(5, 3)).next.recommendedGrams)
        val second = GzclpEngine.evaluate(first, sets(5, 2)).next
        assertEquals(Stage.SECOND, second.stage)
        assertEquals(60_000, second.recommendedGrams)
        val third = GzclpEngine.evaluate(second, sets(6, 1)).next
        assertEquals(Stage.THIRD, third.stage)
        assertEquals(60_000, third.recommendedGrams)
        val reset = GzclpEngine.evaluate(third, sets(10, 0)).next
        assertTrue(reset.pendingReset)
        val restarted = GzclpEngine.confirmT1Reset(reset, 100_000).next
        assertEquals(Stage.FIRST, restarted.stage)
        assertEquals(85_000, restarted.recommendedGrams)
    }

    @Test fun customT1SchemeUsesActualTargetWithoutChangingStageOnAMiss() {
        val second = progress(Tier.T1, Stage.SECOND)
        val adjusted = second.copy(targetSetsOverride = 5, targetRepsOverride = 3)

        val success = GzclpEngine.evaluate(adjusted, sets(5, 3))
        assertEquals(DecisionStatus.INCREASE, success.status)
        assertEquals(62_500, success.next.recommendedGrams)
        assertEquals(Stage.SECOND, success.next.stage)
        assertEquals(5, success.next.targetSetsOverride)
        assertEquals(3, success.next.targetRepsOverride)

        val miss = GzclpEngine.evaluate(adjusted, sets(5, 2))
        assertEquals(DecisionStatus.MAINTAIN, miss.status)
        assertEquals(adjusted, miss.next)
        assertTrue(miss.reason.contains("repeat 5×3+"))

        val partial = GzclpEngine.evaluate(adjusted, sets(4, 3))
        assertEquals(DecisionStatus.SKIPPED, partial.status)
        assertEquals(adjusted, partial.next)
    }

    @Test fun customSchemeDoesNotCountACompletedSetOutsideItsTargetPositions() {
        val adjusted = progress(Tier.T1, Stage.SECOND).copy(
            targetSetsOverride = 5, targetRepsOverride = 3)
        val sets = (0..3).map { CompletedSet(3, 61_000, position = it) } + listOf(
            CompletedSet(0, 61_000, isComplete = false, position = 4),
            CompletedSet(3, 61_000, position = 5)
        )

        val decision = GzclpEngine.evaluate(adjusted, sets)

        assertEquals(DecisionStatus.MAINTAIN, decision.status)
        assertEquals(61_000L, decision.actualWorkingGrams)
        assertEquals(adjusted, decision.next)
    }

    @Test fun t2IsIndependentAndResetsWithConfirmedLoad() {
        val t1 = progress(Tier.T1)
        val t2 = progress(Tier.T2)
        assertEquals(62_500, GzclpEngine.evaluate(t1, sets(5, 3)).next.recommendedGrams)
        val eight = GzclpEngine.evaluate(t2, sets(3, 9)).next
        assertEquals(Stage.SECOND, eight.stage)
        val six = GzclpEngine.evaluate(eight, sets(3, 7)).next
        assertEquals(Stage.THIRD, six.stage)
        val reset = GzclpEngine.evaluate(six, sets(3, 5)).next
        assertTrue(reset.pendingReset)
        val restarted = GzclpEngine.confirmT2Reset(reset, 65_000, WeightUnit.KG).next
        assertEquals(Stage.FIRST, restarted.stage)
        assertEquals(65_000, restarted.cycleStartGrams)
        assertEquals(60_000, t1.recommendedGrams)
    }

    @Test fun t3NeedsCompletedEarlierSetsAndTwentyFiveAmrapReps() {
        val t3 = progress(Tier.T3)
        assertEquals(DecisionStatus.MAINTAIN,
            GzclpEngine.evaluate(t3, listOf(CompletedSet(14, 60_000), CompletedSet(15, 60_000), CompletedSet(25, 60_000))).status)
        assertEquals(DecisionStatus.MAINTAIN, GzclpEngine.evaluate(t3, sets(3, 24)).status)
        assertEquals(DecisionStatus.INCREASE,
            GzclpEngine.evaluate(t3, listOf(CompletedSet(15, 60_000), CompletedSet(15, 60_000), CompletedSet(25, 60_000))).status)
    }

    @Test fun warmupsAndSkippedExerciseDoNotAdvance() {
        val p = progress(Tier.T1)
        assertEquals(DecisionStatus.SKIPPED, GzclpEngine.evaluate(p, listOf(CompletedSet(5, 20_000, isWarmup = true))).status)
        assertEquals(DecisionStatus.SKIPPED, GzclpEngine.evaluate(p, emptyList()).status)
        assertEquals(p, GzclpEngine.evaluate(p, emptyList()).next)
    }

    @Test fun omittedWorkingRowsLeavePartialProgressionUnchanged() {
        val squat = progress(Tier.T1)
        val decision = GzclpEngine.evaluate(squat, sets(3, 3))
        assertEquals(DecisionStatus.SKIPPED, decision.status)
        assertEquals(squat, decision.next)
        assertTrue(decision.reason.contains("Partial exercise"))
        assertEquals(DecisionStatus.ADVANCE_STAGE,
            GzclpEngine.evaluate(squat, sets(3, 3) +
                listOf(CompletedSet(0, 60_000, isComplete = false), CompletedSet(0, 60_000, isComplete = false))).status)
    }

    @Test fun zeroWeightEntriesDoNotBecomeTheNextSquatPrescription() {
        val squat = progress(Tier.T1, load = GzclpWeights.toGrams(135.0, WeightUnit.LB))
        val recorded = listOf(
            CompletedSet(3, squat.recommendedGrams),
            CompletedSet(3, squat.recommendedGrams),
            CompletedSet(3, squat.recommendedGrams),
            CompletedSet(3, 0),
            CompletedSet(0, 0),
        )
        val decision = GzclpEngine.evaluate(squat, recorded)
        assertEquals(DecisionStatus.ADVANCE_STAGE, decision.status)
        assertEquals(Stage.SECOND, decision.next.stage)
        assertEquals(squat.recommendedGrams, decision.next.recommendedGrams)
        assertEquals(squat.recommendedGrams, decision.actualWorkingGrams)
        assertTrue(decision.reason.contains("same weight"))
    }

    @Test fun zeroWeightOnlyLeavesProgressionUnchanged() {
        val squat = progress(Tier.T1)
        val decision = GzclpEngine.evaluate(squat, listOf(CompletedSet(0, 0)))
        assertEquals(DecisionStatus.SKIPPED, decision.status)
        assertEquals(squat, decision.next)
        assertTrue(decision.reason.contains("No valid working weight"))
    }

    @Test fun rotationIsIndependentOfTrainingFrequency() {
        assertEquals(listOf(WorkoutDay.A1, WorkoutDay.B1, WorkoutDay.A2, WorkoutDay.B2, WorkoutDay.A1),
            (0..4).map(GzclpRotation::next))
        assertEquals(2, GzclpRotation.week(3, 3))
        assertEquals(1, GzclpRotation.week(3, 4))
    }

    @Test fun unitConversionAndMicroloadingAreStable() {
        val pounds = GzclpWeights.toGrams(100.0, WeightUnit.LB)
        assertEquals(45_359, pounds)
        assertEquals(100.0, GzclpWeights.fromGrams(pounds, WeightUnit.LB), 0.01)
        assertEquals(45_500, GzclpWeights.roundToIncrement(pounds, 500))
    }

    @Test fun poundConversionSnapsOnlyWithinHalfPoundTolerance() {
        assertEquals(100.0, GzclpWeights.fromGrams(45_361, WeightUnit.LB), 0.0)
        val justOutsideTolerance = 45_362L
        assertEquals(justOutsideTolerance / 453.59237,
            GzclpWeights.fromGrams(justOutsideTolerance, WeightUnit.LB), 0.0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun zeroRoundingIncrementIsRejected() {
        GzclpWeights.roundToIncrement(45_000, 0)
    }

    @Test fun poundLoadsSurviveRepeatedWholeGramConversions() {
        listOf(90.0, 67.5).forEach { pounds ->
            var storedGrams = GzclpWeights.toGrams(pounds, WeightUnit.LB)
            repeat(10) {
                val recovered = GzclpWeights.fromGrams(storedGrams, WeightUnit.LB)
                assertEquals(pounds, recovered, 0.0)
                storedGrams = GzclpWeights.toGrams(recovered, WeightUnit.LB)
            }
        }
        assertEquals(90.25,
            GzclpWeights.fromGrams(GzclpWeights.toGrams(90.25, WeightUnit.LB), WeightUnit.LB),
            0.005)
    }

    @Test fun unfinishedAndAlreadyAppliedSessionsDoNotAdvance() {
        val exercise = SessionExerciseResult(progress(Tier.T1), sets(5, 3), attempted = true)
        assertFalse(GzclpSessionProgression.evaluate(listOf(exercise), false, false).applied)
        assertFalse(GzclpSessionProgression.evaluate(listOf(exercise), true, true).applied)
        assertEquals(DecisionStatus.INCREASE,
            GzclpSessionProgression.evaluate(listOf(exercise), true, false).decisions.single().status)
    }

    @Test fun skippedExerciseIsNotAFailureAndHistoricalSetsAreImmutableInputs() {
        val original = progress(Tier.T1)
        val skipped = SessionExerciseResult(original, sets(1, 2), attempted = false)
        assertEquals(DecisionStatus.SKIPPED,
            GzclpSessionProgression.evaluate(listOf(skipped), true, false).decisions.single().status)
        val accepted = GzclpEngine.evaluate(original, sets(5, 3))
        val correctedHistoricalSets = sets(5, 2)
        assertEquals(62_500, accepted.next.recommendedGrams)
        assertEquals(DecisionStatus.ADVANCE_STAGE,
            GzclpEngine.evaluate(original, correctedHistoricalSets).status)
        assertEquals(62_500, accepted.next.recommendedGrams)
    }
}
