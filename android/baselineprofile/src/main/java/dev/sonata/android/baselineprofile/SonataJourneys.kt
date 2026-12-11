package dev.sonata.android.baselineprofile

import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until

internal val SONATA_PACKAGE: String = BuildConfig.TARGET_PACKAGE
private const val APP_TIMEOUT_MS = 15_000L
private const val UI_TIMEOUT_MS = 5_000L

internal fun MacrobenchmarkScope.startSonata() {
    device.executeShellCommand("pm grant $SONATA_PACKAGE android.permission.POST_NOTIFICATIONS")
    pressHome()
    startActivityAndWait()
    check(device.wait(Until.hasObject(By.pkg(SONATA_PACKAGE).depth(0)), APP_TIMEOUT_MS)) {
        "Sonata did not reach the foreground within $APP_TIMEOUT_MS ms"
    }
}

internal fun MacrobenchmarkScope.completeOnboardingIfNeeded() {
    val next = device.wait(Until.findObject(By.text("Next")), 1_500L) ?: return
    next.click()
    val skipSignIn = device.wait(Until.findObject(By.text("Skip sign in")), UI_TIMEOUT_MS)
        ?: error("Onboarding did not reach the sign-in choice within $UI_TIMEOUT_MS ms")
    skipSignIn.click()
    check(device.wait(Until.hasObject(By.desc("Search")), APP_TIMEOUT_MS)) {
        "Sonata Home did not appear after onboarding"
    }
}

internal fun MacrobenchmarkScope.scrollHomeFeed() {
    val centerX = device.displayWidth / 2
    val startY = device.displayHeight * 3 / 4
    val endY = device.displayHeight / 3
    repeat(3) {
        device.swipe(centerX, startY, centerX, endY, 12)
        device.waitForIdle()
    }
}

internal fun MacrobenchmarkScope.openSearch() {
    val searchTab = device.wait(Until.findObject(By.desc("Search")), UI_TIMEOUT_MS)
        ?: error("Search tab was not available within $UI_TIMEOUT_MS ms")
    searchTab.click()
    device.waitForIdle()
}
