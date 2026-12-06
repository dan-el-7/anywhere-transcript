package com.anywhere.transcript.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

data class PillTab(@DrawableRes val icon: Int, val label: String)

/** Height the floating pill takes above the system navigation bar (68 + 12 + 4). */
val PillNavBarHeight = 84.dp

/** Extra bottom space a screen adds at the end of its scroll so nothing stays under the pill. */
val LocalPillPadding = androidx.compose.runtime.staticCompositionLocalOf { 0.dp }

/**
 * Floating pill navigation, ported from Ratio'd's nav pill. Tap a tab, or
 * press and slide across the pill: the capsule follows the finger, the tab
 * under it lights up and opens, with a haptic tick on every change. On
 * release the capsule springs onto the tab.
 */
@Composable
fun PillNavBar(
    tabs: List<PillTab>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    val currentSelected by rememberUpdatedState(selected)
    val currentOnSelect by rememberUpdatedState(onSelect)
    val scope = rememberCoroutineScope()
    val spring = MaterialTheme.motionScheme.fastSpatialSpec<Float>()

    Box(
        modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(start = 24.dp, end = 24.dp, bottom = 12.dp, top = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            shadowElevation = 6.dp,
            tonalElevation = 3.dp,
            modifier = Modifier
                .fillMaxWidth()
                .height(68.dp),
        ) {
            BoxWithConstraints(Modifier.padding(6.dp)) {
                val density = LocalDensity.current
                val slot = maxWidth / tabs.size
                val slotPx = with(density) { slot.toPx() }
                val maxX = slotPx * (tabs.size - 1)

                // The capsule springs to the active tab, or follows the finger while
                // scrubbing (same gesture as Ratio'd's nav pill).
                val indicatorX = remember { Animatable(selected * slotPx) }
                var scrubbing by remember { mutableStateOf(false) }
                var hover by remember { mutableStateOf<Int?>(null) }
                LaunchedEffect(selected, slotPx) {
                    if (!scrubbing) indicatorX.animateTo(selected * slotPx, spring)
                }
                val stretch = remember { Animatable(1f) }
                LaunchedEffect(scrubbing) { stretch.animateTo(if (scrubbing) 1.1f else 1f, spring) }

                Box(
                    Modifier
                        .offset { IntOffset(indicatorX.value.roundToInt(), 0) }
                        .width(slot)
                        .fillMaxHeight()
                        .graphicsLayer { scaleX = stretch.value }
                        .background(MaterialTheme.colorScheme.secondaryContainer, CircleShape),
                )

                Row(
                    Modifier
                        .fillMaxWidth()
                        .fillMaxHeight()
                        .pointerInput(tabs.size, slotPx) {
                            // Tap a tab, or press and slide across the pill: the capsule follows
                            // the finger and each tab opens as the finger reaches it, with a tick.
                            // A mostly vertical drag is let go.
                            fun at(x: Float) = (x / size.width * tabs.size).toInt().coerceIn(0, tabs.lastIndex)
                            fun follow(x: Float) = (x - slotPx / 2).coerceIn(0f, maxX)
                            awaitEachGesture {
                                val down = awaitFirstDown()
                                val slop = viewConfiguration.touchSlop
                                var moved = Offset.Zero
                                var over = at(down.position.x)
                                hover = over
                                try {
                                    while (true) {
                                        val ch = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                        if (!ch.pressed) {
                                            if (scrubbing) {
                                                scope.launch { indicatorX.animateTo(over * slotPx, spring) }
                                            } else if (!ch.isConsumed) {
                                                val t = at(ch.position.x)
                                                if (t != currentSelected) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                                                currentOnSelect(t)
                                            }
                                            break
                                        }
                                        if (!scrubbing) {
                                            moved += ch.positionChange()
                                            if (abs(moved.y) > slop && abs(moved.y) > abs(moved.x)) break
                                            if (abs(moved.x) > slop) scrubbing = true
                                        }
                                        if (scrubbing) {
                                            ch.consume()
                                            scope.launch { indicatorX.snapTo(follow(ch.position.x)) }
                                            val t = at(ch.position.x)
                                            if (t != over) {
                                                over = t
                                                hover = t
                                                haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                                                currentOnSelect(t)
                                            }
                                        }
                                    }
                                } finally {
                                    scrubbing = false
                                    hover = null
                                }
                            }
                        },
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    tabs.forEachIndexed { i, tab ->
                        val isSel = i == (hover ?: selected)
                        val tint by animateColorAsState(
                            if (isSel) MaterialTheme.colorScheme.onSecondaryContainer
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            label = "tint",
                        )
                        Column(
                            Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                // taps come from the pill's gesture; this keeps tabs usable by screen readers
                                .semantics(mergeDescendants = true) {
                                    role = Role.Tab
                                    this.selected = i == selected
                                    onClick { onSelect(i); true }
                                },
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Icon(painterResource(tab.icon), contentDescription = null, tint = tint, modifier = Modifier.size(24.dp))
                            Text(
                                tab.label,
                                style = if (isSel) MaterialTheme.typography.labelMediumEmphasized else MaterialTheme.typography.labelMedium,
                                color = tint,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}
