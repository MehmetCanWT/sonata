package dev.sonata.android.baselineprofile

import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Release-only performance measurements for startup and primary navigation journeys. */
@LargeTest
@RunWith(AndroidJUnit4::class)
class SonataMacrobenchmark {
    @get:Rule
    val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun coldStartup() = benchmarkRule.measureRepeated(
        packageName = SONATA_PACKAGE,
        metrics = listOf(StartupTimingMetric()),
        compilationMode = CompilationMode.Partial(
            baselineProfileMode = BaselineProfileMode.UseIfAvailable,
        ),
        startupMode = StartupMode.COLD,
        iterations = 10,
        setupBlock = {
            startSonata()
            completeOnboardingIfNeeded()
            pressHome()
        },
        measureBlock = { startActivityAndWait() },
    )

    @Test
    fun homeScroll() = benchmarkRule.measureRepeated(
        packageName = SONATA_PACKAGE,
        metrics = listOf(FrameTimingMetric()),
        compilationMode = CompilationMode.Partial(
            baselineProfileMode = BaselineProfileMode.UseIfAvailable,
        ),
        startupMode = StartupMode.WARM,
        iterations = 10,
        setupBlock = {
            startSonata()
            completeOnboardingIfNeeded()
        },
        measureBlock = { scrollHomeFeed() },
    )

    @Test
    fun openSearch() = benchmarkRule.measureRepeated(
        packageName = SONATA_PACKAGE,
        metrics = listOf(FrameTimingMetric()),
        compilationMode = CompilationMode.Partial(
            baselineProfileMode = BaselineProfileMode.UseIfAvailable,
        ),
        startupMode = StartupMode.WARM,
        iterations = 10,
        setupBlock = {
            startSonata()
            completeOnboardingIfNeeded()
        },
        measureBlock = { openSearch() },
    )
}
