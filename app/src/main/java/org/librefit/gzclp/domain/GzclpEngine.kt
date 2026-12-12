package org.librefit.gzclp.domain

import kotlin.math.roundToLong
import kotlin.math.abs

enum class Tier { T1, T2, T3 }
enum class Stage { FIRST, SECOND, THIRD }
enum class WeightUnit { KG, LB }
enum class DecisionStatus { INCREASE, ADVANCE_STAGE, MAINTAIN, RESET_REQUIRED, RESET_APPLIED, SKIPPED }

/** Stored loads are whole grams; display units never become the source of truth. */
object GzclpWeights {
    fun toGrams(value: Double, unit: WeightUnit): Long =
        (value * if (unit == WeightUnit.KG) 1000.0 else 453.59237).roundToLong()

    fun fromGrams(grams: Long, unit: WeightUnit): Double {
        if (unit == WeightUnit.KG) return grams / 1000.0
        val pounds = grams / 453.59237
        val nearestHalfPound = (pounds * 2).roundToLong() / 2.0
        // A whole-gram store and summed, separately rounded plates can differ by a
        // few grams from a nominal half-pound load.
        return if (abs(pounds - nearestHalfPound) <= 0.005)
            nearestHalfPound else pounds
    }

    fun roundToIncrement(grams: Long, incrementGrams: Long): Long {
        require(incrementGrams > 0)
        return ((grams.toDouble() / incrementGrams).roundToLong() * incrementGrams).coerceAtLeast(0)
    }
}

data class Prescription(val sets: Int, val reps: Int, val amrap: Boolean) {
    val label: String get() = "$sets×$reps${if (amrap) "+" else ""}"
}

/** A progression key is exercise ID plus tier; the same lift in T1 and T2 is independent. */
data class LiftProgress(
    val exerciseId: String,
    val tier: Tier,
    val stage: Stage = Stage.FIRST,
    val recommendedGrams: Long,
    val incrementGrams: Long,
    val cycleStartGrams: Long = recommendedGrams,
    val pendingReset: Boolean = false,
    val targetSetsOverride: Int? = null,
    val targetRepsOverride: Int? = null,
) {
    init {
        require(recommendedGrams >= 0 && incrementGrams > 0 && cycleStartGrams >= 0)
        require((targetSetsOverride == null) == (targetRepsOverride == null))
        require(targetSetsOverride == null || targetSetsOverride in 1..20)
        require(targetRepsOverride == null || targetRepsOverride in 1..30)
    }

    val hasCustomPrescription: Boolean get() = targetSetsOverride != null
}

data class CompletedSet(
    val reps: Int,
    val weightGrams: Long,
    val isWarmup: Boolean = false,
    val isComplete: Boolean = true,
    val position: Int? = null,
) {
    init { require(reps >= 0 && weightGrams >= 0) }
}

data class ProgressionDecision(
    val status: DecisionStatus,
    val next: LiftProgress,
    val reason: String,
    val actualWorkingGrams: Long? = null,
)

private fun skippedDecision(
    progress: LiftProgress,
    reason: String,
    actualWorkingGrams: Long? = null,
) = ProgressionDecision(DecisionStatus.SKIPPED, progress, reason, actualWorkingGrams)

object GzclpEngine {
    fun prescription(tier: Tier, stage: Stage = Stage.FIRST,
        targetSetsOverride: Int? = null, targetRepsOverride: Int? = null): Prescription {
        require((targetSetsOverride == null) == (targetRepsOverride == null))
        if (targetSetsOverride != null && targetRepsOverride != null) {
            require(targetSetsOverride in 1..20 && targetRepsOverride in 1..30)
            return Prescription(targetSetsOverride, targetRepsOverride, tier != Tier.T2)
        }
        return when (tier) {
            Tier.T1 -> when (stage) {
                Stage.FIRST -> Prescription(5, 3, true)
                Stage.SECOND -> Prescription(6, 2, true)
                Stage.THIRD -> Prescription(10, 1, true)
            }
            Tier.T2 -> when (stage) {
                Stage.FIRST -> Prescription(3, 10, false)
                Stage.SECOND -> Prescription(3, 8, false)
                Stage.THIRD -> Prescription(3, 6, false)
            }
            Tier.T3 -> Prescription(3, 15, true)
        }
    }

    fun prescription(progress: LiftProgress): Prescription = prescription(progress.tier, progress.stage,
        progress.targetSetsOverride, progress.targetRepsOverride)

    /** Evaluate once for a finished session. Callers must transactionally guard session completion. */
    fun evaluate(progress: LiftProgress, sets: List<CompletedSet>): ProgressionDecision {
        val working = sets.filter { !it.isWarmup && it.isComplete }
        val target = prescription(progress)
        val targetWorking = if (progress.hasCustomPrescription && working.all { it.position != null })
            working.filter { it.position in 0 until target.sets }.sortedBy { it.position }
        else working
        if (progress.pendingReset) return ProgressionDecision(
            DecisionStatus.RESET_REQUIRED, progress, "Record a new five-rep max to restart this lift."
        )
        if (targetWorking.isEmpty()) return skippedDecision(progress, "Exercise skipped.")
        // A zero-weight entry used to move past an unfinished set is not a training load.
        val actualLoad = targetWorking.lastOrNull { it.weightGrams > 0 }?.weightGrams
            ?: return skippedDecision(progress,
                "No valid working weight was recorded; progression was not changed.")
        if (sets.count { !it.isWarmup } < target.sets) return skippedDecision(
            progress,
            "Partial exercise: remaining working sets were skipped; progression unchanged.",
            actualLoad)
        val success = targetWorking.size >= target.sets &&
            targetWorking.take(target.sets).all { it.reps >= target.reps }
        if (progress.tier == Tier.T3 && !progress.hasCustomPrescription) {
            val firstSetsComplete = working.size >= target.sets &&
                working.take(target.sets - 1).all { it.reps >= target.reps }
            val amrap = working.getOrNull(target.sets - 1)?.reps ?: 0
            return if (firstSetsComplete && amrap >= 25) {
                ProgressionDecision(DecisionStatus.INCREASE,
                    progress.copy(recommendedGrams = actualLoad + progress.incrementGrams),
                    "Final AMRAP reached $amrap reps; increase by the configured increment.", actualLoad)
            } else ProgressionDecision(DecisionStatus.MAINTAIN, progress,
                "Keep this weight until the first two sets reach 15 and the final AMRAP reaches 25 reps.", actualLoad)
        }
        if (success) return ProgressionDecision(DecisionStatus.INCREASE,
            progress.copy(recommendedGrams = actualLoad + progress.incrementGrams),
            "All prescribed working sets and reps were completed.", actualLoad)
        if (progress.hasCustomPrescription) return ProgressionDecision(DecisionStatus.MAINTAIN,
            progress,
            "Adjusted target missed; repeat ${target.label} at the same weight.", actualLoad)
        if (progress.stage != Stage.THIRD) {
            val nextStage = if (progress.stage == Stage.FIRST) Stage.SECOND else Stage.THIRD
            return ProgressionDecision(DecisionStatus.ADVANCE_STAGE,
                progress.copy(stage = nextStage, recommendedGrams = actualLoad),
                "Prescribed reps were missed; use ${prescription(progress.tier, nextStage).label} at the same weight.", actualLoad)
        }
        return if (progress.tier == Tier.T1) ProgressionDecision(DecisionStatus.RESET_REQUIRED,
            progress.copy(recommendedGrams = actualLoad, pendingReset = true),
            "The 10×1+ target was missed. Rest, test a new five-rep max, then restart at about 85%.", actualLoad)
        else ProgressionDecision(DecisionStatus.RESET_REQUIRED,
            progress.copy(recommendedGrams = actualLoad, pendingReset = true),
            "The 3×6 target was missed. Confirm a new 3×10 starting weight modestly above the previous cycle start.", actualLoad)
    }

    fun confirmT1Reset(progress: LiftProgress, testedFiveRepMaxGrams: Long): ProgressionDecision {
        require(progress.tier == Tier.T1 && progress.pendingReset && testedFiveRepMaxGrams > 0)
        val load = GzclpWeights.roundToIncrement((testedFiveRepMaxGrams * 0.85).roundToLong(), progress.incrementGrams)
        return ProgressionDecision(DecisionStatus.RESET_APPLIED,
            progress.copy(stage = Stage.FIRST, recommendedGrams = load, cycleStartGrams = load, pendingReset = false),
            "Restart 5×3+ at approximately 85% of the tested five-rep max.")
    }

    fun confirmT2Reset(progress: LiftProgress, confirmedGrams: Long, unit: WeightUnit): ProgressionDecision {
        require(progress.tier == Tier.T2 && progress.pendingReset)
        val maxIncrease = GzclpWeights.toGrams(if (unit == WeightUnit.KG) 9.0 else 20.0, unit)
        require(confirmedGrams > progress.cycleStartGrams && confirmedGrams <= progress.cycleStartGrams + maxIncrease)
        return ProgressionDecision(DecisionStatus.RESET_APPLIED,
            progress.copy(stage = Stage.FIRST, recommendedGrams = confirmedGrams,
                cycleStartGrams = confirmedGrams, pendingReset = false),
            "Restart 3×10 with a modest increase over the previous cycle's starting weight.")
    }
}

enum class WorkoutDay { A1, B1, A2, B2 }

object GzclpRotation {
    val days = WorkoutDay.entries
    fun next(completedSessions: Int): WorkoutDay = days[Math.floorMod(completedSessions, days.size)]
    fun week(completedSessions: Int, daysPerWeek: Int): Int {
        require(daysPerWeek == 3 || daysPerWeek == 4)
        return completedSessions / daysPerWeek + 1
    }
}

/** A historical edit changes the recorded sets, not the progression snapshot already accepted. */
data class SessionExerciseResult(
    val progress: LiftProgress,
    val sets: List<CompletedSet>,
    val attempted: Boolean,
)

data class SessionProgressionResult(
    val decisions: List<ProgressionDecision>,
    val applied: Boolean,
)

object GzclpSessionProgression {
    fun evaluate(
        exercises: List<SessionExerciseResult>,
        finished: Boolean,
        progressionAlreadyApplied: Boolean,
    ): SessionProgressionResult {
        if (!finished || progressionAlreadyApplied) return SessionProgressionResult(emptyList(), false)
        return SessionProgressionResult(exercises.map { exercise ->
            if (exercise.attempted) GzclpEngine.evaluate(exercise.progress, exercise.sets)
            else skippedDecision(exercise.progress, "Exercise skipped.")
        }, true)
    }
}
