package dev.sonata.android.data

/**
 * Runs a side-effecting [block] and discards any non-cancellation [Throwable] without
 * producing an unused `Result` return-value compiler warning.
 */
inline fun runCatchingUnit(block: () -> Unit) {
    try {
        block()
    } catch (_: Throwable) {
        // Intentionally ignored best-effort cleanup/side effect.
    }
}
