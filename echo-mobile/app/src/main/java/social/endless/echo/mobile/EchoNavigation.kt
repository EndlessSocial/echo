package social.endless.echo.mobile

import android.content.SharedPreferences
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import kotlin.math.floor
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.Role

internal enum class EchoDestination(val label: String, val path: String) {
    Messages("Messages", "M20 3H4a2 2 0 0 0-2 2v14l4-4h14a2 2 0 0 0 2-2V5a2 2 0 0 0-2-2z"),
    Orbit("Orbit", "M12 3a9 9 0 1 0 0 18a9 9 0 1 0 0-18z M12 9a3 3 0 1 0 0 6a3 3 0 1 0 0-6z M19 5l2-2"),
    Publish("Publish", "M6.5 3.5v8M2.5 7.5h8M20.4 8.1l-9.9 9.9-3.6.9.9-3.6 9.9-9.9a1.9 1.9 0 0 1 2.7 2.7z"),
    Feed("Feed", "M4 10.5L12 4l8 6.5V19a1.5 1.5 0 0 1-1.5 1.5H15V15h-6v5.5H5.5A1.5 1.5 0 0 1 4 19z"),
    Network("Network", "M12 3a2.5 2.5 0 1 0 0 5a2.5 2.5 0 1 0 0-5zM6 16a2.5 2.5 0 1 0 0 5a2.5 2.5 0 1 0 0-5zM18 16a2.5 2.5 0 1 0 0 5a2.5 2.5 0 1 0 0-5zM11 8l-4 8m6-8l4 8m-8.5 2.5h7"),
    Search("Search", "M11 4a7 7 0 1 0 0 14a7 7 0 1 0 0-14zM16 16l5 5"),
    Profile("Profile", "M12 3a9 9 0 1 0 0 18a9 9 0 1 0 0-18zM8 17c0-5 8-5 8 0M12 7a2 2 0 1 0 0 4a2 2 0 1 0 0-4z"),
    Rooms("Rooms", "M4 4h16v12H8l-4 4zM8 8h8m-8 4h8"),
    Chain("Chain", "M9 8H7a4 4 0 0 0 0 8h2m6-8h2a4 4 0 0 1 0 8h-2m-6-4h6"),
    Settings("Settings", "M4 6h16M4 12h16M4 18h16M8 4v4m8 2v4m-6 2v4"),
}


private val defaultEchoOrder = listOf(
    EchoDestination.Feed, EchoDestination.Orbit, EchoDestination.Publish,
    EchoDestination.Messages, EchoDestination.Network,
)

internal class EchoNavigationOrder(private val preferences: SharedPreferences) {
    var items by mutableStateOf(
        preferences.getString("order", null).orEmpty().split(',')
            .mapNotNull { token -> EchoDestination.entries.find { it.name == token } }
            .distinct().take(5).takeIf { it.size == 5 } ?: defaultEchoOrder
    )
        private set

    fun swap(from: Int, to: Int) {
        if (from == to || from !in items.indices || to !in items.indices) return
        val order = items.toMutableList()
        val original = order[from]
        order[from] = order[to]
        order[to] = original
        save(order)
    }

    fun replace(slot: Int, destination: EchoDestination) {
        if (slot !in items.indices) return
        val existing = items.indexOf(destination)
        if (existing >= 0) swap(slot, existing)
        else save(items.mapIndexed { index, old -> if (index == slot) destination else old })
    }

    fun reset() = save(defaultEchoOrder)

    private fun save(order: List<EchoDestination>) {
        items = order
        preferences.edit().putString("order", order.joinToString(",") { it.name }).apply()
    }
}

@Composable
internal fun rememberEchoNavigation(): EchoNavigationOrder {
    val context = LocalContext.current.applicationContext
    return remember(context) { EchoNavigationOrder(context.getSharedPreferences("echo-bottom-nav", 0)) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EditEchoNavigation(order: EchoNavigationOrder, slot: Int?, onClose: () -> Unit) {
    var chosen by remember(slot) { mutableIntStateOf(slot ?: 0) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Customize bottom tabs") },
        text = {
            Column(Modifier.heightIn(max = 370.dp).verticalScroll(rememberScrollState())) {
                Text("Select a slot", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    order.items.forEachIndexed { index, destination ->
                        EchoFilterChip(
                            selected = chosen == index,
                            onClick = { chosen = index },
                            label = { Text("${index + 1}. ${destination.label}") },
                        )
                    }
                }
                Text("Choose a tab", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    EchoDestination.entries.forEach { destination ->
                        EchoFilterChip(
                            selected = order.items[chosen] == destination,
                            onClick = { order.replace(chosen, destination) },
                            label = { Text("Place ${destination.label}") },
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Done") } },
        dismissButton = { TextButton(onClick = order::reset) { Text("Reset order") } },
    )
}

@Composable
internal fun EchoBottomBar(
    order: EchoNavigationOrder,
    selected: EchoDestination?,
    onEdit: (Int) -> Unit,
    onSelect: (EchoDestination) -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val edit by rememberUpdatedState(onEdit)
    var dragging by remember { mutableIntStateOf(-1) }
    var target by remember { mutableIntStateOf(-1) }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().background(colors.background)
        .echoLines(colors.primary.copy(alpha = .035f)).windowInsetsPadding(WindowInsets.navigationBars)) {
        HorizontalDivider(color = colors.primary.copy(alpha = .16f))
        Row(Modifier.fillMaxWidth().selectableGroup()) {
            order.items.forEachIndexed { index, destination ->
                val publish = destination == EchoDestination.Publish
                val active = destination == selected
                val tint = when {
                    publish -> colors.onPrimary
                    active -> colors.primary
                    else -> colors.onSurfaceVariant
                }
                Column(
                    Modifier.weight(1f).heightIn(min = 55.dp)
                        .background(if (index == target && target != dragging) colors.primary.copy(alpha = .15f) else Color.Transparent)
                        .pointerInput(index, order.items) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val held = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
                                held.consume()
                                dragging = index
                                target = index
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                try {
                                    // Handle release before selectable sees it, including a hold without movement.
                                    while (true) {
                                        val event = awaitPointerEvent(PointerEventPass.Initial)
                                        val change = event.changes.firstOrNull { it.id == held.id } ?: break
                                        change.consume()
                                        val drop = (index + floor(change.position.x / size.width.coerceAtLeast(1)).toInt())
                                            .coerceIn(order.items.indices)
                                        target = drop
                                        if (!change.pressed) {
                                            if (drop == index) edit(index) else order.swap(index, drop)
                                            break
                                        }
                                    }
                                } finally {
                                    dragging = -1
                                    target = -1
                                }
                            }
                        }
                        .semantics {
                            customActions = listOf(CustomAccessibilityAction("Replace tab") { edit(index); true })
                        }
                        .selectable(selected = active, role = Role.Tab, onClick = { onSelect(destination) }),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Spacer(Modifier.width(32.dp).height(2.dp)
                        .background(if (active) colors.primary else Color.Transparent))
                    Box(
                        Modifier.height(33.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = if (publish) Modifier.size(32.dp).background(colors.primary, CircleShape)
                                else Modifier.size(30.dp),
                            contentAlignment = Alignment.Center,
                        ) { DestinationIcon(destination, tint) }
                    }
                    FixedRowText {
                        Text(
                            destination.label, maxLines = 1,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (active) colors.primary else colors.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DestinationIcon(destination: EchoDestination, tint: Color) {
    EchoLineIcon(destination.path, tint)
}

@Composable
internal fun EchoLineIcon(svgPath: String, tint: Color, iconSize: Dp = 23.dp) {
    val path = remember(svgPath) { PathParser().parsePathString(svgPath).toPath() }
    Canvas(Modifier.size(iconSize)) {
        scale(size.width / 24f, size.height / 24f, pivot = androidx.compose.ui.geometry.Offset.Zero) {
            drawPath(path, tint, style = Stroke(width = 1.75f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
