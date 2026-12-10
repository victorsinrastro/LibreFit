package org.librefit.gzclp.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrainingToolsTest {
    @Test fun exactPlateLoadingUsesSymmetricInventory() {
        val result = PlateCalculator.calculate(60_000, 20_000,
            listOf(Plate(20_000, 2), Plate(10_000, 2), Plate(5_000, 2)))
        assertEquals(60_000, result.actualGrams)
        assertEquals(listOf(Plate(20_000, 1)), result.perSide)
    }

    @Test fun constrainedInventoryFindsClosestFeasibleLoad() {
        val result = PlateCalculator.calculate(31_000, 20_000,
            listOf(Plate(5_000, 2), Plate(2_500, 1), Plate(500, 2)))
        assertEquals(31_000, result.actualGrams)
        assertEquals(listOf(Plate(5_000, 1), Plate(500, 1)), result.perSide)
    }

    @Test fun plateLoadingRecalculatesWhenBenchTargetChangesFrom110To90Lb() {
        val bar = GzclpWeights.toGrams(45.0, WeightUnit.LB)
        val inventory = listOf(
            Plate(GzclpWeights.toGrams(25.0, WeightUnit.LB), 2),
            Plate(GzclpWeights.toGrams(10.0, WeightUnit.LB), 4),
            Plate(GzclpWeights.toGrams(5.0, WeightUnit.LB), 2),
            Plate(GzclpWeights.toGrams(2.5, WeightUnit.LB), 2),
        )
        val original = PlateCalculator.calculate(GzclpWeights.toGrams(110.0, WeightUnit.LB), bar, inventory)
        val updated = PlateCalculator.calculate(GzclpWeights.toGrams(90.0, WeightUnit.LB), bar, inventory)
        assertEquals(110.0, GzclpWeights.fromGrams(original.actualGrams, WeightUnit.LB), 0.01)
        assertEquals(90.0, GzclpWeights.fromGrams(updated.actualGrams, WeightUnit.LB), 0.01)
        assertTrue(updated.perSide != original.perSide)
    }

    @Test fun edited85LbWarmupUsesCurrentTargetAndReportsPlateInventoryDifference() {
        val lb = WeightUnit.LB
        val bar = GzclpWeights.toGrams(45.0, lb)
        val target = GzclpWeights.toGrams(85.0, lb)
        val tenPoundPlate = GzclpWeights.toGrams(10.0, lb)
        val exact = PlateCalculator.calculate(target, bar, listOf(Plate(tenPoundPlate, 4)))

        assertEquals(85.0, GzclpWeights.fromGrams(exact.actualGrams, lb), 0.01)
        assertEquals(0.0, GzclpWeights.fromGrams(exact.differenceGrams, lb), 0.01)
        assertEquals(listOf(Plate(tenPoundPlate, 2)), exact.perSide)

        val limited = PlateCalculator.calculate(target, bar, listOf(
            Plate(tenPoundPlate, 2),
            Plate(GzclpWeights.toGrams(5.0, lb), 2),
            Plate(GzclpWeights.toGrams(2.5, lb), 2),
        ))
        assertEquals(80.0, GzclpWeights.fromGrams(limited.actualGrams, lb), 0.01)
        assertEquals(-5.0, GzclpWeights.fromGrams(limited.differenceGrams, lb), 0.01)
    }

    @Test fun warmupsStayBelowWorkingWeightAndAboveBar() {
        val inventory = listOf(Plate(20_000, 2), Plate(10_000, 2), Plate(5_000, 2), Plate(2_500, 2))
        val steps = WarmupGenerator.generate(60_000, 20_000, inventory)
        assertEquals(20_000, steps.first().grams)
        assertTrue(steps.all { it.grams in 20_000 until 60_000 })
        assertTrue(steps.zipWithNext().all { it.first.grams < it.second.grams })
        assertTrue(WarmupGenerator.generate(15_000, 20_000, inventory).isEmpty())
    }

    @Test fun poundWarmupNear66RoundsTo65WithDefaultPlates() {
        val lb = WeightUnit.LB
        val bar = GzclpWeights.toGrams(45.0, lb)
        val inventory = listOf(45.0, 35.0, 25.0, 10.0, 5.0, 2.5)
            .map { Plate(GzclpWeights.toGrams(it, lb), 2) }
        val steps = WarmupGenerator.generate(GzclpWeights.toGrams(165.0, lb), bar,
            inventory, unit = lb)
        assertEquals(65.0, GzclpWeights.fromGrams(steps[1].grams, lb), 0.005)
        assertTrue(steps.all { GzclpWeights.fromGrams(it.grams, lb) % 5.0 == 0.0 })
    }

    @Test fun poundWarmupMidpointRoundsUpToTheNextFivePounds() {
        val lb = WeightUnit.LB
        val bar = GzclpWeights.toGrams(45.0, lb)
        val inventory = listOf(45.0, 35.0, 25.0, 10.0, 5.0, 2.5)
            .map { Plate(GzclpWeights.toGrams(it, lb), 2) }
        val steps = WarmupGenerator.generate(GzclpWeights.toGrams(168.75, lb), bar,
            inventory, template = listOf(40 to 5), unit = lb)

        assertEquals(70.0, GzclpWeights.fromGrams(steps.last().grams, lb), 0.0)
    }

    @Test fun poundWarmupUsesClosestAttainableWeightWithCustomPlates() {
        val lb = WeightUnit.LB
        val steps = WarmupGenerator.generate(
            GzclpWeights.toGrams(165.0, lb),
            GzclpWeights.toGrams(45.0, lb),
            listOf(Plate(GzclpWeights.toGrams(8.0, lb), 2)),
            template = listOf(40 to 5),
            unit = lb,
        )

        assertEquals(listOf(45.0, 61.0), steps.map { GzclpWeights.fromGrams(it.grams, lb) })
    }

    @Test fun performedVolumeUsesOnlyValidCompletedWorkingSets() {
        val lb = WeightUnit.LB
        val sets = listOf(
            CompletedSet(8, GzclpWeights.toGrams(90.0, lb)),
            CompletedSet(8, GzclpWeights.toGrams(90.0, lb)),
            CompletedSet(5, GzclpWeights.toGrams(67.5, lb)),
            CompletedSet(5, GzclpWeights.toGrams(45.0, lb), isWarmup = true),
            CompletedSet(0, 0),
            CompletedSet(8, GzclpWeights.toGrams(100.0, lb), isComplete = false),
        )
        assertEquals(1777.5, PerformedVolume.inUnit(sets, lb), 0.0)
    }

    @Test fun deadlineSurvivesClockAdvancePauseAndAdjustment() {
        val timer = RestDeadline(190_000)
        assertEquals(90_000, timer.remaining(100_000))
        val paused = timer.pause(120_000)
        assertEquals(70_000, paused.remaining(180_000))
        assertEquals(85_000, paused.adjust(180_000, 15_000).remaining(200_000))
        assertEquals(85_000, paused.adjust(180_000, 15_000).resume(200_000).remaining(200_000))
    }

    @Test fun recordsRecalculateFromActualWorkingSets() {
        val old = listOf(Performance("squat", 60_000, 3), Performance("squat", 40_000, 12, warmup = true))
        val before = Records.forExercise(old, "squat")
        assertEquals(60_000L, before.heaviestGrams)
        assertEquals(3, before.bestRepsByWeight[60_000])
        assertTrue(Records.newRecords(before, Performance("squat", 60_000, 4))
            .contains("Rep record at this weight"))
        val corrected = Records.forExercise(listOf(Performance("squat", 60_000, 2)), "squat")
        assertEquals(2, corrected.bestRepsByWeight[60_000])
    }

    @Test fun recordTimelineRebuildsAfterHistoricalCorrection() {
        val first = RecordSession(1, 100, listOf(Performance("squat", 60_000, 3),
            Performance("squat", 20_000, 5, warmup = true)))
        val second = RecordSession(2, 200, listOf(Performance("squat", 65_000, 3)))
        val original = Records.history(listOf(first, second))
        assertEquals(RecordKind.BASELINE, original.first().kind)
        assertTrue(original.any { it.sessionId == 2L && it.kind == RecordKind.HEAVIEST })
        val corrected = Records.history(listOf(first.copy(sets = listOf(Performance("squat", 70_000, 3))), second))
        assertTrue(corrected.none { it.sessionId == 2L && it.kind == RecordKind.HEAVIEST })
    }
}
