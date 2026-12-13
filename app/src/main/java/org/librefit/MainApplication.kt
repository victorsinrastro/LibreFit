/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 * Copyright (c) 2024-2026. The LibreFit Contributors
 *
 * LibreFit is subject to additional terms covering author attribution and trademark usage;
 * see the ADDITIONAL_TERMS.md and TRADEMARK_POLICY.md files in the project root.
 */

package org.librefit

import android.app.Application
import android.app.ActivityManager
import android.os.Build
import android.os.Process
import androidx.work.Configuration
import androidx.hilt.work.HiltWorkerFactory
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.librefit.db.repository.DatasetRepository
import org.librefit.gzclp.data.TrainingSyncCoordinator
import org.librefit.util.GlobalExceptionHandler
import javax.inject.Inject

@HiltAndroidApp
class MainApplication : Application(), Configuration.Provider {
    @Inject
    lateinit var globalExceptionHandler: GlobalExceptionHandler

    @Inject
    lateinit var datasetRepository: DatasetRepository

    @Inject
    lateinit var trainingSyncCoordinator: TrainingSyncCoordinator

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).build()

    override fun onCreate() {
        super.onCreate()
        // Setup global exception handler
        globalExceptionHandler.initialize()

        // Update dataset on each app update
        datasetRepository.updateDatasetOnAppUpdate()

        if (isMainProcess())
            trainingSyncCoordinator.watchInvalidations(CoroutineScope(SupervisorJob() + Dispatchers.IO))
    }

    private fun isMainProcess(): Boolean {
        val process = if (Build.VERSION.SDK_INT >= 28) Application.getProcessName() else {
            (getSystemService(ACTIVITY_SERVICE) as ActivityManager).runningAppProcesses
                ?.firstOrNull { it.pid == Process.myPid() }?.processName
        }
        return process == packageName
    }
}
