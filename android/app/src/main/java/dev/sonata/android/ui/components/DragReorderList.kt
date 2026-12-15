/*
 * Unified, gesture-safe drag-to-reorder primitives for Android Jetpack Compose.
 *
 * Key design invariants:
 * 1. Pointer input is attached to the stable list container (NOT shifting child rows), so
 *    reordering items mid-gesture never cancels pointer tracking after a single row swap.
 * 2. Parent scrolling and ModalBottomSheet swipe-to-dismiss are locked while dragging, and
 *    a NestedScrollConnection absorbs stray scroll/fling deltas.
 * 3. Visual translation is deferred to the Draw phase via Modifier.graphicsLayer { ... }.
 * 4. Compact lists commit any mutated order on both release and unexpected cancel so user
 *    reordering is never silently lost.
 */
package dev.sonata.android.ui.components

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlin.math.abs

/**
 * Generates stable, occurrence-unique keys for a list of IDs without embedding positional indices,
 * so Compose preserves item identity when tracks swap positions during drag-to-reorder.
 */
internal fun buildStableOccurrenceKeys(ids: List<String>, prefix: String = ""): List<String> {
    val seen = HashMap<String, Int>(ids.size)
    return buildList(ids.size) {
        for (raw in ids) {
            val occ = seen.getOrDefault(raw, 0)
            seen[raw] = occ + 1
            val base = if (occ == 0) raw else "$raw#$occ"
            add(if (prefix.isEmpty()) base else "$prefix$base")
        }
    }
}

/**
 * Nested scroll guard that consumes all post-scroll and fling deltas while [isDraggingProvider]
 * returns true, preventing parent `ModalBottomSheet` or scrollable containers from closing or
 * stealing vertical drags.
 */
@Composable
internal fun rememberDragLockNestedScrollConnection(
    isDraggingProvider: () -> Boolean,
): NestedScrollConnection {
    val latestIsDragging by rememberUpdatedState(isDraggingProvider)
    return remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
                if (latestIsDragging()) available else Offset.Zero

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset = if (latestIsDragging()) available else Offset.Zero

            override suspend fun onPreFling(available: Velocity): Velocity =
                if (latestIsDragging()) available else Velocity.Zero

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity =
                if (latestIsDragging()) available else Velocity.Zero
        }
    }
}

internal enum class DragHandleSide {
    Start,
    End,
}

/**
 * Waits on [PointerEventPass.Initial] for either:
 * - Immediate vertical drag in the drag-handle zone (with a tighter slop than system scroll), OR
 * - A long-press anywhere else on the row (leaving normal taps and scrolls completely untouched).
 *
 * Running on [PointerEventPass.Initial] ensures container-level drag tracking wins BEFORE
 * `LazyColumn`'s internal scrollable, parent `verticalScroll`, or `ModalBottomSheet` dismiss
 * gestures can consume the touch stream.
 */
private suspend fun AwaitPointerEventScope.awaitVerticalDragStartInitial(
    pointerId: PointerId,
    startPosition: Offset,
    inHandleZone: Boolean,
): Pair<Boolean, Float> {
    val touchSlop = viewConfiguration.touchSlop
    if (inHandleZone) {
        val handleSlop = (touchSlop * 0.6f).coerceAtLeast(4f)
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == pointerId } ?: return false to 0f
            if (!change.pressed) return false to 0f
            val totalDx = change.position.x - startPosition.x
            val totalDy = change.position.y - startPosition.y
            if (abs(totalDy) >= handleSlop && abs(totalDy) >= abs(totalDx)) {
                change.consume()
                return true to totalDy
            }
            if (abs(totalDx) >= touchSlop && abs(totalDx) > abs(totalDy) * 1.5f) {
                return false to 0f
            }
        }
    } else {
        val timeout = viewConfiguration.longPressTimeoutMillis
        val endedBeforeLongPress = withTimeoutOrNull(timeout) {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == pointerId } ?: return@withTimeoutOrNull true
                if (!change.pressed) return@withTimeoutOrNull true
                if ((change.position - startPosition).getDistance() > touchSlop) {
                    return@withTimeoutOrNull true
                }
            }
        }
        return (endedBeforeLongPress == null) to 0f
    }
}

private suspend fun AwaitPointerEventScope.trackVerticalDragInitial(
    pointerId: PointerId,
    onDeltaY: (Float) -> Unit,
) {
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        val change = event.changes.firstOrNull { it.id == pointerId } ?: break
        if (!change.pressed) {
            change.consume()
            break
        }
        val dy = change.positionChange().y
        change.consume()
        if (dy != 0f) {
            onDeltaY(dy)
        }
    }
}

@Stable
internal class LazyListDragReorderState(
    val listState: LazyListState,
    private val haptics: HapticFeedback,
    private val autoScrollEdgePx: Float,
    private val maxAutoScrollSpeedPxPerSec: Float,
) {
    var headerItemCount: Int = 0
    var itemCount: Int = 0
    var onMoveCallback: (Int, Int) -> Unit = { _, _ -> }

    var draggingTrackIndex by mutableStateOf<Int?>(null)
        private set
    var draggingItemKey by mutableStateOf<Any?>(null)
        private set
    var draggingOffsetY by mutableFloatStateOf(0f)
        private set

    internal var autoScrollVelocityPxPerSec by mutableFloatStateOf(0f)
        private set

    val isDragging: Boolean
        get() = draggingTrackIndex != null

    fun isItemDragging(stableKey: Any): Boolean =
        draggingItemKey != null && draggingItemKey == stableKey

    fun offsetForItem(stableKey: Any): Float =
        if (draggingItemKey != null && draggingItemKey == stableKey) draggingOffsetY else 0f

    internal fun findTrackIndexAtY(y: Float): Pair<Int, Any>? {
        val visible = listState.layoutInfo.visibleItemsInfo
        val maxListIdx = headerItemCount + itemCount - 1
        for (info in visible) {
            if (info.index < headerItemCount || info.index > maxListIdx) continue
            val top = info.offset.toFloat()
            val bottom = top + info.size.toFloat()
            if (y in top..bottom) {
                return (info.index - headerItemCount) to info.key
            }
        }
        return null
    }

    internal fun startDrag(trackIndex: Int, itemKey: Any) {
        draggingTrackIndex = trackIndex
        draggingItemKey = itemKey
        draggingOffsetY = 0f
        autoScrollVelocityPxPerSec = 0f
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
    }

    internal fun onDragDelta(deltaY: Float) {
        val currentIdx = draggingTrackIndex ?: return
        draggingOffsetY += deltaY
        checkAndPerformSwap(currentIdx)
        updateAutoScrollVelocity()
    }

    internal fun onAutoScrolled(consumedPx: Float) {
        val currentIdx = draggingTrackIndex ?: return
        if (consumedPx == 0f) return
        // List scrolled by `consumedPx`, so the item shifted by `-consumedPx` relative to pointer.
        draggingOffsetY += consumedPx
        checkAndPerformSwap(currentIdx)
        updateAutoScrollVelocity()
    }

    internal fun endDrag() {
        draggingTrackIndex = null
        draggingItemKey = null
        draggingOffsetY = 0f
        autoScrollVelocityPxPerSec = 0f
    }

    private fun checkAndPerformSwap(startIdx: Int) {
        var currentIdx = startIdx
        var guard = 0
        while (guard < 8) {
            guard++
            val layout = listState.layoutInfo
            val currentListIdx = headerItemCount + currentIdx
            val currentInfo = layout.visibleItemsInfo.firstOrNull { it.index == currentListIdx }
                ?: break
            val draggedCenter = currentInfo.offset + currentInfo.size * 0.5f + draggingOffsetY

            var swapped = false
            if (currentIdx < itemCount - 1) {
                val nextInfo = layout.visibleItemsInfo.firstOrNull { it.index == currentListIdx + 1 }
                if (nextInfo != null) {
                    val nextMid = nextInfo.offset + nextInfo.size * 0.5f
                    if (draggedCenter > nextMid) {
                        val firstIdx = listState.firstVisibleItemIndex
                        val firstOff = listState.firstVisibleItemScrollOffset
                        val deltaOffset = (nextInfo.offset - currentInfo.offset).toFloat()
                        onMoveCallback(currentIdx, currentIdx + 1)
                        draggingTrackIndex = currentIdx + 1
                        draggingOffsetY -= deltaOffset
                        if (currentListIdx == firstIdx || currentListIdx + 1 == firstIdx) {
                            listState.requestScrollToItem(firstIdx, firstOff)
                        }
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        currentIdx += 1
                        swapped = true
                    }
                }
            }
            if (!swapped && currentIdx > 0) {
                val prevInfo = layout.visibleItemsInfo.firstOrNull { it.index == currentListIdx - 1 }
                if (prevInfo != null) {
                    val prevMid = prevInfo.offset + prevInfo.size * 0.5f
                    if (draggedCenter < prevMid) {
                        val firstIdx = listState.firstVisibleItemIndex
                        val firstOff = listState.firstVisibleItemScrollOffset
                        val deltaOffset = (currentInfo.offset - prevInfo.offset).toFloat()
                        onMoveCallback(currentIdx, currentIdx - 1)
                        draggingTrackIndex = currentIdx - 1
                        draggingOffsetY += deltaOffset
                        if (currentListIdx == firstIdx || currentListIdx - 1 == firstIdx) {
                            listState.requestScrollToItem(firstIdx, firstOff)
                        }
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        currentIdx -= 1
                        swapped = true
                    }
                }
            }
            if (!swapped) break
        }
    }

    private fun updateAutoScrollVelocity() {
        val currentIdx = draggingTrackIndex ?: run {
            autoScrollVelocityPxPerSec = 0f
            return
        }
        val layout = listState.layoutInfo
        val currentInfo = layout.visibleItemsInfo.firstOrNull {
            it.index == headerItemCount + currentIdx
        } ?: run {
            autoScrollVelocityPxPerSec = 0f
            return
        }
        val draggedTop = currentInfo.offset + draggingOffsetY
        val draggedBottom = draggedTop + currentInfo.size
        val viewportTop = layout.viewportStartOffset.toFloat()
        val viewportBottom = layout.viewportEndOffset.toFloat()

        autoScrollVelocityPxPerSec = when {
            draggedBottom > viewportBottom - autoScrollEdgePx && currentIdx < itemCount - 1 -> {
                val factor = ((draggedBottom - (viewportBottom - autoScrollEdgePx)) / autoScrollEdgePx)
                    .coerceIn(0f, 1.5f)
                maxAutoScrollSpeedPxPerSec * factor
            }
            draggedTop < viewportTop + autoScrollEdgePx && currentIdx > 0 -> {
                val factor = (((viewportTop + autoScrollEdgePx) - draggedTop) / autoScrollEdgePx)
                    .coerceIn(0f, 1.5f)
                -maxAutoScrollSpeedPxPerSec * factor
            }
            else -> 0f
        }
    }
}

@Composable
internal fun rememberLazyListDragReorderState(
    listState: LazyListState,
    headerItemCount: Int,
    itemCount: Int,
    onMove: (fromIndex: Int, toIndex: Int) -> Unit,
): LazyListDragReorderState {
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val autoScrollEdgePx = with(density) { 68.dp.toPx() }
    val maxSpeedPxPerSec = with(density) { 780.dp.toPx() }

    val state = remember(listState, haptics, autoScrollEdgePx, maxSpeedPxPerSec) {
        LazyListDragReorderState(
            listState = listState,
            haptics = haptics,
            autoScrollEdgePx = autoScrollEdgePx,
            maxAutoScrollSpeedPxPerSec = maxSpeedPxPerSec,
        )
    }
    state.headerItemCount = headerItemCount
    state.itemCount = itemCount
    state.onMoveCallback = onMove

    LaunchedEffect(state, state.isDragging) {
        if (!state.isDragging) return@LaunchedEffect
        var lastNanos = withFrameNanos { it }
        while (state.isDragging) {
            val now = withFrameNanos { it }
            val dtSecs = ((now - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
            lastNanos = now
            val velocity = state.autoScrollVelocityPxPerSec
            if (velocity != 0f && dtSecs > 0f) {
                val consumed = state.listState.scrollBy(velocity * dtSecs)
                state.onAutoScrolled(consumed)
            }
        }
    }

    return state
}

/**
 * Container-level pointer handler for `LazyColumn` drag-to-reorder.
 * Grabbing the drag handle starts dragging immediately; long-pressing anywhere on a row
 * also starts dragging. Normal vertical scrolling remains unaffected outside drag mode.
 */
@Composable
internal fun Modifier.lazyListDragReorder(
    state: LazyListDragReorderState,
    enabled: Boolean,
    handleSide: DragHandleSide = DragHandleSide.Start,
    handleZoneWidth: Dp = 64.dp,
): Modifier {
    if (!enabled) return this
    val density = LocalDensity.current
    val handleZonePx = with(density) { handleZoneWidth.toPx() }
    val dragLockConnection = rememberDragLockNestedScrollConnection { state.isDragging }

    return this
        .nestedScroll(dragLockConnection)
        .pointerInput(state, handleSide, handleZonePx) {
            awaitEachGesture {
                val down = awaitFirstDown(
                    requireUnconsumed = false,
                    pass = PointerEventPass.Initial,
                )
                val hit = state.findTrackIndexAtY(down.position.y) ?: return@awaitEachGesture
                val (trackIdx, itemKey) = hit
                val inHandleZone = when (handleSide) {
                    DragHandleSide.Start -> down.position.x <= handleZonePx
                    DragHandleSide.End -> down.position.x >= (size.width - handleZonePx)
                }

                val (started, initialDeltaY) = awaitVerticalDragStartInitial(
                    pointerId = down.id,
                    startPosition = down.position,
                    inHandleZone = inHandleZone,
                )
                if (!started) return@awaitEachGesture

                state.startDrag(trackIdx, itemKey)
                if (initialDeltaY != 0f) {
                    state.onDragDelta(initialDeltaY)
                }
                try {
                    trackVerticalDragInitial(down.id) { dy ->
                        state.onDragDelta(dy)
                    }
                } finally {
                    state.endDrag()
                }
            }
        }
}

/**
 * Container-level grab-and-drag reorderable column for bounded lists (e.g. Lyrics Provider
 * Priority bottom sheet, Extensions Stream Priority list).
 *
 * - Attaches `pointerInput` to the outer `Column`, never to shifting child rows.
 * - Immediately starts dragging from the handle zone OR via long-press anywhere on a row.
 * - Reports [onDraggingChanged] so parent `ModalBottomSheet` / `verticalScroll` can lock gestures.
 * - Commits the final order on release AND on unexpected gesture cancellation if mutated.
 */
@Composable
internal fun <T> ReorderableColumn(
    items: List<T>,
    itemKey: (T) -> Any,
    onReorderCommit: (List<T>) -> Unit,
    modifier: Modifier = Modifier,
    itemSpacing: Dp = 8.dp,
    handleSide: DragHandleSide = DragHandleSide.End,
    handleZoneWidth: Dp = 64.dp,
    onDraggingChanged: (Boolean) -> Unit = {},
    itemContent: @Composable (index: Int, item: T, isDragging: Boolean) -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val handleZonePx = with(density) { handleZoneWidth.toPx() }
    val spacingPx = with(density) { itemSpacing.toPx() }

    var draftItems by remember { mutableStateOf(items) }
    var draggingIndex by remember { mutableIntStateOf(-1) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }

    val latestItems by rememberUpdatedState(items)
    val latestOnCommit by rememberUpdatedState(onReorderCommit)
    val latestOnDraggingChanged by rememberUpdatedState(onDraggingChanged)
    val itemTops = remember { mutableMapOf<Int, Float>() }
    val itemHeights = remember { mutableMapOf<Int, Float>() }

    // Sync external updates only while the user is NOT actively dragging.
    LaunchedEffect(items, draggingIndex) {
        if (draggingIndex < 0) {
            draftItems = items
        }
    }

    val dragLockConnection = rememberDragLockNestedScrollConnection { draggingIndex >= 0 }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .nestedScroll(dragLockConnection)
            .pointerInput(handleSide, handleZonePx) {
                awaitEachGesture {
                    val down = awaitFirstDown(
                        requireUnconsumed = false,
                        pass = PointerEventPass.Initial,
                    )
                    val currentList = draftItems
                    if (currentList.size < 2) return@awaitEachGesture

                    var hitIndex = -1
                    for (i in currentList.indices) {
                        val top = itemTops[i] ?: continue
                        val h = itemHeights[i] ?: continue
                        if (down.position.y >= top - spacingPx * 0.5f &&
                            down.position.y <= top + h + spacingPx * 0.5f
                        ) {
                            hitIndex = i
                            break
                        }
                    }
                    if (hitIndex < 0) return@awaitEachGesture

                    val inHandleZone = when (handleSide) {
                        DragHandleSide.Start -> down.position.x <= handleZonePx
                        DragHandleSide.End -> down.position.x >= (size.width - handleZonePx)
                    }

                    val (started, initialDeltaY) = awaitVerticalDragStartInitial(
                        pointerId = down.id,
                        startPosition = down.position,
                        inHandleZone = inHandleZone,
                    )
                    if (!started) return@awaitEachGesture

                    var activeIdx = hitIndex
                    var didMutate = false
                    draggingIndex = activeIdx
                    dragOffsetY = initialDeltaY
                    latestOnDraggingChanged(true)
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)

                    fun stepSwaps() {
                        var guard = 0
                        while (guard < 8) {
                            guard++
                            val curTop = itemTops[activeIdx] ?: break
                            val curH = itemHeights[activeIdx] ?: break
                            val centerY = curTop + curH * 0.5f + dragOffsetY
                            var swapped = false
                            if (activeIdx < draftItems.lastIndex) {
                                val nextTop = itemTops[activeIdx + 1]
                                val nextH = itemHeights[activeIdx + 1]
                                if (nextTop != null && nextH != null && centerY > nextTop + nextH * 0.5f) {
                                    val pitch = nextH + spacingPx
                                    val mutable = draftItems.toMutableList()
                                    val moved = mutable.removeAt(activeIdx)
                                    mutable.add(activeIdx + 1, moved)
                                    draftItems = mutable
                                    itemTops[activeIdx + 1] = curTop + nextH + spacingPx
                                    itemHeights[activeIdx] = nextH
                                    itemHeights[activeIdx + 1] = curH
                                    activeIdx += 1
                                    draggingIndex = activeIdx
                                    dragOffsetY -= pitch
                                    didMutate = true
                                    swapped = true
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                            }
                            if (!swapped && activeIdx > 0) {
                                val prevTop = itemTops[activeIdx - 1]
                                val prevH = itemHeights[activeIdx - 1]
                                if (prevTop != null && prevH != null && centerY < prevTop + prevH * 0.5f) {
                                    val pitch = prevH + spacingPx
                                    val mutable = draftItems.toMutableList()
                                    val moved = mutable.removeAt(activeIdx)
                                    mutable.add(activeIdx - 1, moved)
                                    draftItems = mutable
                                    itemTops[activeIdx] = prevTop + curH + spacingPx
                                    itemHeights[activeIdx - 1] = curH
                                    itemHeights[activeIdx] = prevH
                                    activeIdx -= 1
                                    draggingIndex = activeIdx
                                    dragOffsetY += pitch
                                    didMutate = true
                                    swapped = true
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                            }
                            if (!swapped) break
                        }
                    }

                    if (initialDeltaY != 0f) {
                        stepSwaps()
                    }

                    try {
                        trackVerticalDragInitial(down.id) { dy ->
                            dragOffsetY += dy
                            stepSwaps()
                        }
                    } finally {
                        val committed = draftItems
                        draggingIndex = -1
                        dragOffsetY = 0f
                        latestOnDraggingChanged(false)
                        if (didMutate) {
                            latestOnCommit(committed)
                        } else {
                            draftItems = latestItems
                        }
                    }
                }
            },
        verticalArrangement = Arrangement.spacedBy(itemSpacing),
    ) {
        draftItems.forEachIndexed { idx, item ->
            key(itemKey(item)) {
                val isDragging = draggingIndex == idx
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .onPlaced { coords ->
                            itemTops[idx] = coords.positionInParent().y
                            itemHeights[idx] = coords.size.height.toFloat()
                        }
                        .zIndex(if (isDragging) 4f else 0f)
                        .graphicsLayer {
                            translationY = if (isDragging) dragOffsetY else 0f
                            val scale = if (isDragging) 1.02f else 1f
                            scaleX = scale
                            scaleY = scale
                            shadowElevation = if (isDragging) 14f else 0f
                        },
                ) {
                    itemContent(idx, item, isDragging)
                }
            }
        }
    }
}
