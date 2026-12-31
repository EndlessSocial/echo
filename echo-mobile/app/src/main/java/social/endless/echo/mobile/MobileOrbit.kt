package social.endless.echo.mobile

import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable
internal fun MobileOrbit(
    spaces: SpacesState,
    feed: FeedState,
    onOpenSpace: (Space) -> Unit,
    onOpenSpaces: () -> Unit,
    onOpenNetwork: () -> Unit,
    onOpenWeb: (Uri) -> Unit,
    modifier: Modifier = Modifier,
    followedIds: Set<String> = emptySet(),
) {
    val mapSpaces = spaces.items.sortedByDescending { it.id in followedIds }.take(6)
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = mapSpaces.firstOrNull { it.id == selectedId } ?: mapSpaces.firstOrNull()

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("Orbit", style = MaterialTheme.typography.headlineMedium)
            Text(
                "Explore public spaces and open the opt-in Nearby map.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item {
            EchoPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Find people near you", style = MaterialTheme.typography.titleLarge)
                    Text("Find local people, meetups and spaces. Nearby only shares a rough area after you opt in.")
                    EchoButton(onClick = {
                        onOpenWeb(
                            echoUri("home").buildUpon()
                                .appendQueryParameter("tab", "orbit")
                                .appendQueryParameter("view", "nearby")
                                .build()
                        )
                    }) { Text("Open Nearby map on Echo") }
                }
            }
        }
        item {
            EchoPanel(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Public space activity", style = MaterialTheme.typography.titleLarge)
                    when {
                        mapSpaces.isNotEmpty() -> {
                            OrbitMap(mapSpaces, selected?.id, onSelect = { selectedId = it.id })
                            Text(
                                "${spaces.items.size} public spaces · ${feed.entries.size} loaded feed items",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium,
                            )
                            selected?.let { space ->
                                Text(space.name, style = MaterialTheme.typography.titleMedium)
                                if (space.id in followedIds) {
                                    Text("Followed on this device", style = MaterialTheme.typography.labelMedium)
                                }
                                if (space.description.isNotBlank()) {
                                    Text(space.description, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                }
                                EchoOutlinedButton(onClick = { onOpenSpace(space) }) { Text("Browse this space") }
                            }
                        }
                        spaces.loading -> {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text("Loading public spaces…")
                        }
                        spaces.failed -> Text("The public space directory couldn’t load.")
                        else -> Text("No public spaces loaded.")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = onOpenSpaces) { Text("All spaces") }
                        TextButton(onClick = onOpenNetwork) { Text("Network") }
                    }
                }
            }
        }
    }
}

@Composable
private fun OrbitMap(spaces: List<Space>, selectedId: String?, onSelect: (Space) -> Unit) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth().height(208.dp)) {
        val middleX = maxWidth / 2
        val middleY = maxHeight / 2
        val radius = minOf(middleX, middleY) - 28.dp
        val positions = spaces.mapIndexed { index, space ->
            val angle = index * 2 * PI / spaces.size - PI / 2
            Triple(space, middleX + radius * cos(angle).toFloat(), middleY + radius * sin(angle).toFloat())
        }
        Canvas(Modifier.matchParentSize()) {
            val middle = Offset(middleX.toPx(), middleY.toPx())
            drawCircle(colors.outlineVariant, radius.toPx(), middle, style = Stroke(1.dp.toPx()))
            positions.forEach { (space, x, y) ->
                val tint = if (space.id == selectedId) colors.primary else colors.outlineVariant
                drawLine(tint, middle, Offset(x.toPx(), y.toPx()), 1.dp.toPx())
            }
        }
        Box(
            Modifier.align(Alignment.Center).size(56.dp).clip(CircleShape).background(colors.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Text("Echo", style = MaterialTheme.typography.labelLarge)
        }
        positions.forEach { (space, x, y) ->
            val active = space.id == selectedId
            Box(
                Modifier.offset(x - 24.dp, y - 24.dp).size(48.dp)
                    .clip(CircleShape)
                    .background(if (active) colors.primary else colors.secondaryContainer)
                    .clickable(role = Role.Button, onClickLabel = "Select space") { onSelect(space) }
                    .semantics {
                        contentDescription = space.name
                        selected = active
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    space.name.take(2).uppercase(),
                    color = if (active) colors.onPrimary else colors.onSecondaryContainer,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}
