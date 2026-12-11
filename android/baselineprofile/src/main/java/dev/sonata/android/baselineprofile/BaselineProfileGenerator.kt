package dev.sonata.android.baselineprofile

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Generates release Baseline Profile rules for deterministic startup, Home, and Search journeys. */
@LargeTest
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
    @get:Rule
    val baselineProfileRule = BaselineProfileRule()

    @Test
    fun generate() = baselineProfileRule.collect(
        packageName = SONATA_PACKAGE,
        maxIterations = 15,
        stableIterations = 3,
        includeInStartupProfile = true,
    ) {
        startSonata()
        completeOnboardingIfNeeded()
        scrollHomeFeed()
        openSearch()
    }
}
