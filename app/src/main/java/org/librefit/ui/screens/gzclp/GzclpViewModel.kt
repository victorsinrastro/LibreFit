/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.librefit.ui.screens.gzclp

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.librefit.db.entity.*
import org.librefit.db.repository.GzclpRepository
import org.librefit.db.repository.ReplayPreview
import org.librefit.gzclp.data.TrainingBackup
import org.librefit.gzclp.data.TrainingAnalysisExport
import org.librefit.gzclp.data.TrainingMeasurements
import org.librefit.gzclp.data.HealthConnectJsonlImport
import org.librefit.gzclp.data.GzclpRestNotification
import org.librefit.gzclp.data.TrainingSyncConfigStore
import org.librefit.gzclp.data.TrainingSyncCoordinator
import org.librefit.gzclp.data.trainingSyncStatusText
import android.net.Uri
import org.librefit.gzclp.domain.GzclpWeights
import org.librefit.gzclp.domain.WeightUnit

data class DefaultLift(val workout: Int, val position: Int, val id: String, val name: String, val tier: String) {
    val key get() = "$id:$tier"
    val templateId get() = "${workout}_${position}_${key}"
}

val defaultLifts = listOf(
    DefaultLift(0, 0, "Barbell_Full_Squat", "Squat", "T1"),
    DefaultLift(0, 1, "Barbell_Bench_Press_-_Medium_Grip", "Bench Press", "T2"),
    DefaultLift(0, 2, "Wide-Grip_Lat_Pulldown", "Lat Pulldown", "T3"),
    DefaultLift(1, 0, "Standing_Military_Press", "Overhead Press", "T1"),
    DefaultLift(1, 1, "Barbell_Deadlift", "Deadlift", "T2"),
    DefaultLift(1, 2, "One-Arm_Dumbbell_Row", "Dumbbell Row", "T3"),
    DefaultLift(2, 0, "Barbell_Bench_Press_-_Medium_Grip", "Bench Press", "T1"),
    DefaultLift(2, 1, "Barbell_Full_Squat", "Squat", "T2"),
    DefaultLift(2, 2, "Wide-Grip_Lat_Pulldown", "Lat Pulldown", "T3"),
    DefaultLift(3, 0, "Barbell_Deadlift", "Deadlift", "T1"),
    DefaultLift(3, 1, "Standing_Military_Press", "Overhead Press", "T2"),
    DefaultLift(3, 2, "One-Arm_Dumbbell_Row", "Dumbbell Row", "T3"),
)

@HiltViewModel
class GzclpViewModel @Inject constructor(
    private val repository: GzclpRepository,
    private val backup: TrainingBackup,
    private val analysisExport: TrainingAnalysisExport,
    private val measurements: TrainingMeasurements,
    private val healthImport: HealthConnectJsonlImport,
    private val restNotification: GzclpRestNotification,
    private val onboardingDraftStore: GzclpOnboardingDraftStore,
    private val trainingSyncConfig: TrainingSyncConfigStore,
    private val trainingSyncCoordinator: TrainingSyncCoordinator
) : ViewModel() {
    private val sessionEditMutex = Mutex()
    val ready = MutableStateFlow(false)
    val trainingSyncBaseUrl = MutableStateFlow(trainingSyncConfig.baseUrl())
    val trainingSyncStatus = trainingSyncCoordinator.observeStatus().map(::trainingSyncStatusText)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000),
            "0 imported · 0 received · 0 waiting · 0 newer in vault · 0 need attention\n" +
                "Last success: none · Last error: none")
    val onboardingDraft = MutableStateFlow<GzclpOnboardingDraft?>(null)
    init { viewModelScope.launch {
        onboardingDraft.value = onboardingDraftStore.draft.first()
        repository.program.first()
        repository.activeSession.first()?.session?.let { session ->
            if (session.restDeadlineMillis > 0 || session.restPausedMillis > 0)
                restNotification.show(session)
        }
        ready.value = true
    } }
    fun saveOnboardingDraft(value: GzclpOnboardingDraft) = viewModelScope.launch {
        onboardingDraftStore.save(value)
    }
    fun saveTrainingSync(baseUrl: String, token: String): kotlinx.coroutines.Job = viewModelScope.launch {
        try {
            trainingSyncCoordinator.saveConfig(baseUrl, token)
            trainingSyncBaseUrl.value = if (baseUrl.isBlank() && token.isBlank()) "" else trainingSyncConfig.baseUrl()
            clearError()
        } catch (e: Exception) {
            error.value = e.message ?: "Sync settings could not be saved"
            retryLabel.value = null
            retryAction = null
        }
    }
    val program = repository.program.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val templates = repository.templates.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val progress = repository.progress.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val active = repository.activeSession.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val history = repository.history.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val measurementDefinitions = measurements.definitions.stateIn(viewModelScope,
        SharingStarted.WhileSubscribed(5_000), emptyList())
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val sessionMeasurements = repository.activeSession.flatMapLatest { active ->
        if (active == null) flowOf(emptyList()) else measurements.observations("SESSION", active.session.id.toString())
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val detailedHistory = repository.history.mapLatest { sessions ->
        sessions.filter { it.status == "COMPLETED" }.mapNotNull { repository.getSession(it.id) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val selectedSession = MutableStateFlow<GzclpSessionWithDetails?>(null)
    val openingSession = MutableStateFlow(false)
    private var openSessionJob: Job? = null
    private var openSessionRequest = 0
    val busy = MutableStateFlow(false)
    val error = MutableStateFlow<String?>(null)
    val retryLabel = MutableStateFlow<String?>(null)
    private var retryAction: (() -> Unit)? = null
    private fun clearError() { error.value = null; retryLabel.value = null; retryAction = null }
    private fun recoverableError(message: String, label: String, action: () -> Unit) {
        error.value = message
        retryLabel.value = label
        retryAction = action
    }
    private fun validationOrRetry(errorCause: Exception, context: String, label: String,
        action: () -> Unit) {
        if (errorCause is IllegalArgumentException) {
            error.value = "$context: ${errorCause.message.orEmpty()}"
            retryLabel.value = null
            retryAction = null
        } else recoverableError("$context. ${errorCause.message.orEmpty()}", label, action)
    }
    fun dismissError() = clearError()
    fun retryFailedAction() {
        val action = retryAction ?: return
        clearError()
        action()
    }
    val restorePreview = MutableStateFlow<String?>(null)
    val replayPreview = MutableStateFlow<ReplayPreview?>(null)
    val healthPreview = MutableStateFlow<String?>(null)
    private var pendingRestore: String? = null
    private var pendingHealthUri: Uri? = null

    fun exportBackup(uri: Uri): kotlinx.coroutines.Job = viewModelScope.launch {
        try { backup.export(uri); clearError() }
        catch (e: Exception) { recoverableError("Backup was not exported. ${e.message.orEmpty()}",
            "Retry export") { exportBackup(uri) } }
    }
    fun exportCsv(uri: Uri): kotlinx.coroutines.Job = viewModelScope.launch {
        try { backup.exportCsv(uri); clearError() }
        catch (e: Exception) { recoverableError("CSV was not exported. ${e.message.orEmpty()}",
            "Retry export") { exportCsv(uri) } }
    }
    fun exportAnalysis(uri: Uri, includeNotes: Boolean, includeExternal: Boolean): kotlinx.coroutines.Job =
        viewModelScope.launch {
            try {
                analysisExport.export(uri, TrainingAnalysisExport.Privacy(includeNotes, includeExternal))
                clearError()
            } catch (e: Exception) {
                recoverableError("Analysis archive was not exported. ${e.message.orEmpty()}",
                    "Retry export") { exportAnalysis(uri, includeNotes, includeExternal) }
            }
        }
    fun defineMeasurement(key: String, label: String, type: String, unit: String?,
        minimum: Double?, maximum: Double?): kotlinx.coroutines.Job = viewModelScope.launch {
        try { measurements.define(key, label, type, unit, minimum, maximum); clearError() }
        catch (e: Exception) { validationOrRetry(e, "Measurement was not added", "Retry add") {
            defineMeasurement(key, label, type, unit, minimum, maximum) } }
    }

    fun recordSessionMeasurement(definition: TrainingMeasurementDefinitionEntity, sessionId: Long,
        value: String): kotlinx.coroutines.Job = viewModelScope.launch {
        try {
            val number = if (definition.valueType == "NUMBER") value.toDoubleOrNull()
                ?: throw IllegalArgumentException("Enter a number") else null
            val boolean = if (definition.valueType == "BOOLEAN") when (value.lowercase()) {
                "yes", "true" -> true
                "no", "false" -> false
                else -> throw IllegalArgumentException("Choose yes or no")
            } else null
            measurements.record(definition.id, "SESSION", sessionId.toString(), System.currentTimeMillis(),
                numberValue = number, textValue = if (definition.valueType == "TEXT") value else null,
                booleanValue = boolean, quality = "SELF_REPORTED")
            clearError()
        } catch (e: Exception) { validationOrRetry(e, "Measurement was not saved", "Retry save") {
            recordSessionMeasurement(definition, sessionId, value) } }
    }

    fun deleteSessionMeasurement(id: String): kotlinx.coroutines.Job = viewModelScope.launch {
        try { measurements.deleteObservation(id); clearError() }
        catch (e: Exception) { recoverableError("Measurement was not deleted. ${e.message.orEmpty()}",
            "Retry delete") { deleteSessionMeasurement(id) } }
    }

    fun clearRevisionHistory(): kotlinx.coroutines.Job = viewModelScope.launch {
        try { measurements.clearRevisionHistory(); clearError() }
        catch (e: Exception) { recoverableError("Revision history was not cleared. ${e.message.orEmpty()}",
            "Retry clear") { clearRevisionHistory() } }
    }

    fun previewHealthImport(uri: Uri): kotlinx.coroutines.Job = viewModelScope.launch {
        try {
            healthPreview.value = healthImport.preview(uri)
            pendingHealthUri = uri
            clearError()
        } catch (e: Exception) { validationOrRetry(e, "Health export could not be read",
            "Retry preview") { previewHealthImport(uri) } }
    }

    fun cancelHealthImport() { pendingHealthUri = null; healthPreview.value = null }

    fun confirmHealthImport(): kotlinx.coroutines.Job = viewModelScope.launch {
        val uri = pendingHealthUri ?: return@launch
        try {
            healthImport.import(uri)
            cancelHealthImport()
            clearError()
        } catch (e: Exception) { validationOrRetry(e, "Health observations were not imported",
            "Retry import") { confirmHealthImport() } }
    }
    fun previewRestore(uri: Uri): kotlinx.coroutines.Job = viewModelScope.launch {
        try {
            val document = backup.read(uri)
            restorePreview.value = backup.preview(document)
            pendingRestore = document
            clearError()
        } catch (e: Exception) { validationOrRetry(e, "Backup could not be opened", "Retry import") {
            previewRestore(uri) } }
    }
    fun cancelRestore() { pendingRestore = null; restorePreview.value = null }
    fun confirmRestore(): kotlinx.coroutines.Job = viewModelScope.launch {
        try {
            backup.restore(pendingRestore ?: return@launch) { previous, restored, sessions ->
                trainingSyncCoordinator.mergeRestoredOutbox(previous, restored, sessions)
            }
            trainingSyncCoordinator.reconcileAndSchedule(force = true)
            selectedSession.value = null
            cancelRestore()
            clearError()
        } catch (e: Exception) { validationOrRetry(e, "Backup was not restored; existing data is still available",
            "Retry restore") { confirmRestore() } }
    }

    fun configure(unit: WeightUnit, days: Int, loads: Map<String, String>, increments: Map<String, String>) {
        viewModelScope.launch {
            try {
                val unique = defaultLifts.distinctBy { it.key }
                val entities = unique.map { lift ->
                    val load = loads[lift.key]?.toDoubleOrNull()
                        ?: kotlin.error("Enter a starting weight for ${lift.name} ${lift.tier}.")
                    require(load > 0) { "Starting weights must be greater than zero." }
                    val increment = increments[lift.key]?.toDoubleOrNull()
                        ?: if (lift.id == "Barbell_Deadlift" || lift.id == "Barbell_Full_Squat") 5.0 else 2.5
                    require(increment > 0) { "Increments must be greater than zero." }
                    GzclpProgressEntity(
                        progressionKey = lift.key,
                        exerciseId = lift.id,
                        tier = lift.tier,
                        recommendedGrams = GzclpWeights.toGrams(load, unit),
                        incrementGrams = GzclpWeights.toGrams(increment, unit)
                    )
                }
                repository.configure(
                    GzclpProgramEntity(unit = unit.name, daysPerWeek = days,
                        barGrams = if (unit == WeightUnit.KG) 20_000 else GzclpWeights.toGrams(45.0, WeightUnit.LB),
                        plateInventory = if (unit == WeightUnit.KG)
                            "20000:2,15000:2,10000:2,5000:2,2500:2,1250:2"
                        else listOf(45.0, 35.0, 25.0, 10.0, 5.0, 2.5)
                            .joinToString(",") { "${GzclpWeights.toGrams(it, WeightUnit.LB)}:2" }),
                    defaultLifts.map {
                        GzclpTemplateExerciseEntity(
                            id = it.templateId, workoutIndex = it.workout, position = it.position,
                            exerciseId = it.id, exerciseName = it.name, tier = it.tier,
                            progressionKey = it.key
                        )
                    },
                    entities
                )
                onboardingDraftStore.clear()
                error.value = null
            } catch (e: Exception) { error.value = e.message }
        }
    }

    fun start(): kotlinx.coroutines.Job = viewModelScope.launch {
        val current = program.value ?: return@launch
        busy.value = true
        try { repository.startSession(current.nextWorkoutIndex); clearError() }
        catch (e: Exception) { recoverableError("Workout could not start. ${e.message.orEmpty()}",
            "Retry start") { start() } }
        finally { busy.value = false }
    }

    fun saveSet(set: GzclpSetEntity): kotlinx.coroutines.Job = viewModelScope.launch {
        try {
            sessionEditMutex.withLock {
                repository.saveSet(set)
                selectedSession.value?.let { selected ->
                    selectedSession.value = repository.getSession(selected.session.id)
                }
            }
            clearError()
        } catch (e: Exception) {
            recoverableError("Set was not saved. ${e.message.orEmpty()}", "Retry save") { saveSet(set) }
        }
    }
    private fun runEdit(
        fallbackMessage: String? = null,
        onSuccess: () -> Unit = {},
        onFailure: ((Exception) -> Unit)? = null,
        update: suspend () -> Unit
    ) = viewModelScope.launch {
        try {
            update()
            onSuccess()
        } catch (e: Exception) {
            onFailure?.invoke(e) ?: run { error.value = e.message ?: fallbackMessage }
        }
    }

    private fun runSessionEdit(
        fallbackMessage: String? = null,
        onSuccess: () -> Unit = {},
        onFailure: ((Exception) -> Unit)? = null,
        update: suspend () -> Unit
    ) = runEdit(fallbackMessage, onSuccess, onFailure) {
        sessionEditMutex.withLock { update() }
    }

    fun saveExercise(exercise: GzclpSessionExerciseEntity) =
        runSessionEdit("Exercise change could not be saved.") { repository.saveExercise(exercise) }
    fun adjustActiveLiftToFiveByThree(exerciseId: Long) = runSessionEdit(
        "The 5×3 scheme could not be saved.",
        onSuccess = { clearError() }
    ) { repository.adjustActiveLiftToFiveByThree(exerciseId) }
    fun substituteSession(exerciseId: Long, replacementId: String, replacementName: String,
        workingGrams: Long) = runSessionEdit("Exercise could not be substituted.") {
            repository.substituteSessionExercise(exerciseId, replacementId, replacementName, workingGrams)
            error.value = null
        }
    fun undoSessionSubstitution(exerciseId: Long) =
        runSessionEdit("Substitution could not be undone.") {
            repository.restoreSessionExercise(exerciseId)
            error.value = null
        }
    fun replaceFutureExercise(templateId: String, replacementId: String,
        replacementName: String, startingGrams: Long) = runEdit(
        fallbackMessage = "Program exercise could not be changed.",
        onSuccess = { error.value = null }
    ) {
        repository.replaceTemplateExercise(templateId, replacementId, replacementName, startingGrams)
    }
    fun saveSession(session: GzclpSessionEntity): kotlinx.coroutines.Job = viewModelScope.launch {
        try {
            sessionEditMutex.withLock {
                repository.saveSession(session)
                restNotification.show(session)
            }
            clearError()
        } catch (e: Exception) {
            recoverableError("Workout change was not saved. ${e.message.orEmpty()}", "Retry save") {
                saveSession(session)
            }
        }
    }
    fun addWarmup(exercise: GzclpSessionExerciseEntity) =
        runSessionEdit("Warm-up could not be added.") {
            repository.saveSet(GzclpSetEntity(
                sessionExerciseId = exercise.id, position = -1, targetReps = 5,
                targetGrams = exercise.recommendedGrams, warmup = true
            ))
        }

    private fun updateActiveTimer(
        fallbackMessage: String,
        update: suspend (Long) -> Unit
    ) = viewModelScope.launch {
        val id = active.value?.session?.id ?: return@launch
        try { sessionEditMutex.withLock { update(id) }; clearError() }
        catch (e: Exception) { error.value = e.message ?: fallbackMessage }
    }

    fun pauseSessionTimer() = updateActiveTimer("Timer could not be paused.") { repository.pauseSessionTimer(it) }

    fun resumeSessionTimer() = updateActiveTimer("Timer could not be resumed.") { repository.resumeSessionTimer(it) }

    fun resolveSessionTimer(activeMinutes: Long) =
        updateActiveTimer("Duration could not be saved.") { repository.resolveSessionTimer(it, activeMinutes) }

    fun generateWarmups(exercise: GzclpSessionExerciseEntity): kotlinx.coroutines.Job = runSessionEdit(
        onSuccess = { clearError() },
        onFailure = { e -> recoverableError("Warm-ups were not generated. ${e.message.orEmpty()}",
            "Retry warm-ups") { generateWarmups(exercise) } }
    ) {
        repository.generateWarmups(exercise.id)
    }

    fun replacePendingWarmups(exercise: GzclpSessionExerciseEntity) = runSessionEdit {
        repository.generateWarmups(exercise.id, replacePending = true)
    }

    fun deleteSet(id: Long) = runSessionEdit("Set could not be removed.") { repository.deleteSet(id) }

    private fun skipPendingSets(
        exercise: GzclpSessionExerciseEntity,
        fallbackMessage: String,
        skip: suspend (Long) -> Unit
    ) = runSessionEdit(fallbackMessage) { skip(exercise.id) }

    fun skipPendingWarmups(exercise: GzclpSessionExerciseEntity) =
        skipPendingSets(exercise, "Warm-ups could not be skipped.") { repository.skipPendingWarmups(it) }

    fun skipPendingWorkingSets(exercise: GzclpSessionExerciseEntity) =
        skipPendingSets(exercise, "Working sets could not be skipped.") { repository.skipPendingWorkingSets(it) }

    fun moveSet(set: GzclpSetEntity, direction: Int) = viewModelScope.launch {
        sessionEditMutex.withLock {
            val item = active.value?.exercises?.firstOrNull { it.exercise.id == set.sessionExerciseId }
                ?: return@withLock
            val siblings = item.sets.filter { it.warmup == set.warmup &&
                (set.warmup || it.position >= item.exercise.targetSets) }.sortedBy { it.position }
            val index = siblings.indexOfFirst { it.id == set.id }
            val other = siblings.getOrNull(index + direction) ?: return@withLock
            repository.saveSet(set.copy(position = other.position))
            repository.saveSet(other.copy(position = set.position))
        }
    }

    fun addWorkingSet(exercise: GzclpSessionExerciseEntity) = viewModelScope.launch {
        sessionEditMutex.withLock {
            val item = active.value?.exercises?.firstOrNull { it.exercise.id == exercise.id } ?: return@withLock
            val position = (item.sets.filter { !it.warmup }.maxOfOrNull { it.position } ?: -1) + 1
            repository.saveSet(GzclpSetEntity(sessionExerciseId = exercise.id, position = position,
                targetReps = exercise.targetReps, actualReps = exercise.targetReps,
                targetGrams = exercise.recommendedGrams, actualGrams = exercise.recommendedGrams))
        }
    }

    fun finish() = viewModelScope.launch {
        val id = active.value?.session?.id ?: return@launch
        busy.value = true
        try {
            sessionEditMutex.withLock {
                repository.finishSession(id)
                restNotification.cancel(id)
                selectedSession.value = repository.getSession(id)
            }
            error.value = null
        } catch (e: Exception) { error.value = e.message }
        finally { busy.value = false }
    }

    fun abandon() = viewModelScope.launch {
        val id = active.value?.session?.id ?: return@launch
        sessionEditMutex.withLock { repository.abandonSession(id); restNotification.cancel(id) }
    }

    fun openSession(id: Long) {
        val request = ++openSessionRequest
        openSessionJob?.cancel()
        openingSession.value = true
        openSessionJob = viewModelScope.launch {
            try {
                val loaded = repository.getSession(id)
                if (request == openSessionRequest && isActive) selectedSession.value = loaded
            }
            finally {
                if (request == openSessionRequest) openingSession.value = false
            }
        }
    }
    fun closeSession() {
        openSessionRequest++
        openSessionJob?.cancel()
        openSessionJob = null
        openingSession.value = false
        selectedSession.value = null
    }

    fun previewHistoricalCorrection(id: Long): kotlinx.coroutines.Job = viewModelScope.launch {
        try { replayPreview.value = repository.previewHistoricalCorrection(id); clearError() }
        catch (e: Exception) { recoverableError("Correction impact could not be calculated. ${e.message.orEmpty()}",
            "Retry preview") { previewHistoricalCorrection(id) } }
    }
    fun cancelHistoricalCorrection() { replayPreview.value = null }
    fun applyHistoricalCorrection() = viewModelScope.launch {
        val approved = replayPreview.value ?: return@launch
        try {
            val applied = sessionEditMutex.withLock { repository.applyHistoricalCorrection(approved) }
            if (applied) {
                selectedSession.value = repository.getSession(approved.sessionId)
                replayPreview.value = null
                error.value = null
            } else error.value = "Training changed since the preview. Review the correction again."
        } catch (e: Exception) { error.value = e.message }
    }

    fun updateProgram(program: GzclpProgramEntity): kotlinx.coroutines.Job = viewModelScope.launch {
        try { repository.saveProgram(program); clearError() }
        catch (e: Exception) { validationOrRetry(e, "Program settings were not saved",
            "Retry save") { updateProgram(program) } }
    }
    fun updateProgress(entity: GzclpProgressEntity): kotlinx.coroutines.Job = viewModelScope.launch {
        try { repository.saveProgress(entity); clearError() }
        catch (e: Exception) { validationOrRetry(e, "Lift progression was not saved",
            "Retry save") { updateProgress(entity) } }
    }
    fun updateTemplate(entity: GzclpTemplateExerciseEntity): kotlinx.coroutines.Job = viewModelScope.launch {
        try { repository.saveTemplate(entity); clearError() }
        catch (e: Exception) { validationOrRetry(e, "Workout exercise was not saved",
            "Retry save") { updateTemplate(entity) } }
    }
    fun removeTemplate(entity: GzclpTemplateExerciseEntity): kotlinx.coroutines.Job = viewModelScope.launch {
        try { repository.deleteTemplate(entity.id); clearError() }
        catch (e: Exception) { validationOrRetry(e, "Workout exercise was not removed",
            "Retry remove") { removeTemplate(entity) } }
    }
    fun confirmT1Reset(key: String, fiveRm: Long): kotlinx.coroutines.Job = viewModelScope.launch {
        try { repository.confirmT1Reset(key, fiveRm); clearError() }
        catch (e: Exception) { validationOrRetry(e, "T1 reset was not saved",
            "Retry reset") { confirmT1Reset(key, fiveRm) } }
    }
    fun confirmT2Reset(key: String, load: Long): kotlinx.coroutines.Job = viewModelScope.launch {
        try { repository.confirmT2Reset(key, load); clearError() }
        catch (e: Exception) { validationOrRetry(e, "T2 reset was not saved",
            "Retry reset") { confirmT2Reset(key, load) } }
    }
}
