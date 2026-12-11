/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.librefit.ui.screens.gzclp

import org.junit.Assert.assertEquals
import org.junit.Test
import org.librefit.gzclp.domain.CompletedSet
import org.librefit.gzclp.domain.GzclpWeights
import org.librefit.gzclp.domain.WeightUnit

class GzclpSummaryFormatTest {
    @Test fun poundWeightsKeepWholeAndHalfPoundValues() {
        val lb = WeightUnit.LB

        assertEquals("90", GzclpSummaryFormat.weight(GzclpWeights.toGrams(90.0, lb), lb))
        assertEquals("67.5", GzclpSummaryFormat.weight(GzclpWeights.toGrams(67.5, lb), lb))
    }

    @Test fun performedVolumeFormatsTheKnownCompletedSetFixture() {
        val lb = WeightUnit.LB
        val sets = listOf(
            CompletedSet(8, GzclpWeights.toGrams(90.0, lb)),
            CompletedSet(8, GzclpWeights.toGrams(90.0, lb)),
            CompletedSet(5, GzclpWeights.toGrams(67.5, lb)),
            CompletedSet(5, GzclpWeights.toGrams(45.0, lb), isWarmup = true),
            CompletedSet(0, 0),
            CompletedSet(8, GzclpWeights.toGrams(100.0, lb), isComplete = false),
        )

        assertEquals("1777.5", GzclpSummaryFormat.volume(sets, lb))
    }
}
