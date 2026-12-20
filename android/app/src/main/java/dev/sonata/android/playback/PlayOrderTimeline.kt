package dev.sonata.android.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi

/**
 * Reorders a [Timeline]'s windows and periods into the shuffled playback order so Android Auto
 * displays the exact upcoming queue the phone plays. [order] maps `shownIndex -> realIndex`.
 */
@OptIn(UnstableApi::class)
class PlayOrderTimeline private constructor(
    private val inner: Timeline,
    val order: IntArray,
) : Timeline() {
    private val inverse = IntArray(order.size).also { inv ->
        for ((shownAt, real) in order.withIndex()) inv[real] = shownAt
    }
    private val periodOrder: IntArray
    private val periodInverse = IntArray(inner.periodCount)
    private val firstPeriod = IntArray(order.size)

    init {
        val window = Window()
        val periods = ArrayList<Int>(inner.periodCount)
        for ((shownAt, real) in order.withIndex()) {
            inner.getWindow(real, window)
            firstPeriod[shownAt] = periods.size
            for (p in window.firstPeriodIndex..window.lastPeriodIndex) {
                periods += p
            }
        }
        periodOrder = periods.toIntArray()
        for ((shownAt, real) in periodOrder.withIndex()) {
            periodInverse[real] = shownAt
        }
    }

    fun shownIndexOf(realIndex: Int): Int =
        if (realIndex in inverse.indices) inverse[realIndex] else realIndex

    fun realIndexOf(shownIndex: Int): Int =
        if (shownIndex in order.indices) order[shownIndex] else shownIndex

    override fun getWindowCount(): Int = inner.windowCount

    override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window {
        inner.getWindow(order[windowIndex], window, defaultPositionProjectionUs)
        val count = window.lastPeriodIndex - window.firstPeriodIndex
        window.firstPeriodIndex = firstPeriod[windowIndex]
        window.lastPeriodIndex = firstPeriod[windowIndex] + count
        return window
    }

    override fun getPeriodCount(): Int = inner.periodCount

    override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period {
        inner.getPeriod(periodOrder[periodIndex], period, setIds)
        period.windowIndex = inverse[period.windowIndex]
        return period
    }

    override fun getIndexOfPeriod(uid: Any): Int =
        inner.getIndexOfPeriod(uid).let { if (it == C.INDEX_UNSET) it else periodInverse[it] }

    override fun getUidOfPeriod(periodIndex: Int): Any =
        inner.getUidOfPeriod(periodOrder[periodIndex])

    companion object {
        fun of(timeline: Timeline): PlayOrderTimeline? {
            if (timeline.periodCount == 0 || timeline.windowCount <= 1) return null
            val order = ArrayList<Int>(timeline.windowCount)
            var idx = timeline.getFirstWindowIndex(/* shuffleModeEnabled = */ true)
            while (idx != C.INDEX_UNSET && order.size < timeline.windowCount) {
                order += idx
                idx = timeline.getNextWindowIndex(idx, Player.REPEAT_MODE_OFF, /* shuffleModeEnabled = */ true)
            }
            if (order.size != timeline.windowCount || order.toSet().size != order.size) return null
            return PlayOrderTimeline(timeline, order.toIntArray())
        }

        /**
         * Pure helper for mapping a custom logical index order onto a list without mutating it.
         */
        fun remapOrder(realCount: Int, shuffledOrder: List<Int>): IntArray? {
            if (realCount <= 1 || shuffledOrder.size != realCount) return null
            val unique = shuffledOrder.toSet()
            if (unique.size != realCount || unique.any { it !in 0 until realCount }) return null
            return shuffledOrder.toIntArray()
        }
    }
}
