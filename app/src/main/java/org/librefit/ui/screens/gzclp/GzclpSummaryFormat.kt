/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.librefit.ui.screens.gzclp

import org.librefit.gzclp.domain.CompletedSet
import org.librefit.gzclp.domain.GzclpWeights
import org.librefit.gzclp.domain.PerformedVolume
import org.librefit.gzclp.domain.WeightUnit
import java.util.Locale

internal object GzclpSummaryFormat {
    fun weight(grams: Long, unit: WeightUnit): String =
        decimal(GzclpWeights.fromGrams(grams, unit))

    fun volume(sets: List<CompletedSet>, unit: WeightUnit): String =
        decimal(PerformedVolume.inUnit(sets, unit))

    private fun decimal(value: Double): String =
        String.format(Locale.US, "%.3f", value).trimEnd('0').trimEnd('.')
}
