package social.endless.echo.mobile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale

private enum class SpaceSort(val label: String) {
    Active("Most posts"),
    Popular("Most members"),
    Recent("Newest"),
    Alphabetical("Name"),
}

@Composable
internal fun MobileSpaces(
    state: SpacesState,
    onRetry: () -> Unit,
    onOpenSpace: (Space) -> Unit,
    modifier: Modifier = Modifier,
    followedIds: Set<String> = emptySet(),
    onToggleFollow: (Space) -> Unit = {},
    privateSpaces: List<Space> = emptyList(),
    onJoinPrivate: () -> Unit = {},
    onCreate: () -> Unit = {},
) {
    var query by rememberSaveable { mutableStateOf("") }
    var followingOnly by rememberSaveable { mutableStateOf(false) }
    var category by rememberSaveable { mutableStateOf<String?>(null) }
    var sort by rememberSaveable { mutableStateOf(SpaceSort.Active) }
    var sortMenuOpen by remember { mutableStateOf(false) }

    val categories = remember(state.items) {
        state.items.mapNotNull { categoryKey(it.category) }.distinct().sorted()
    }
    val activeCategory = category?.takeIf { it in categories }
    val term = query.trim()
    val scopedSpaces = remember(state.items, followingOnly, followedIds) {
        if (followingOnly) state.items.filter { it.id in followedIds } else state.items
    }
    val visible = remember(scopedSpaces, activeCategory, term, sort) {
        val comparator: Comparator<Space> = when (sort) {
            SpaceSort.Active -> compareByDescending<Space> { it.postCount }
            SpaceSort.Popular -> compareByDescending { it.memberCount }
            SpaceSort.Recent -> compareByDescending { it.createdAt }
            SpaceSort.Alphabetical -> compareBy { it.name.lowercase(Locale.ROOT) }
        }
        scopedSpaces.filter { space ->
            val key = categoryKey(space.category)
            (activeCategory == null || key == activeCategory) &&
                (term.isEmpty() || space.name.contains(term, ignoreCase = true) ||
                    space.description.contains(term, ignoreCase = true) ||
                    (key != null && categoryLabel(key).contains(term, ignoreCase = true)))
        }.sortedWith(comparator.thenBy { it.name.lowercase(Locale.ROOT) }.thenBy { it.id })
    }
    val featured = remember(state.items) {
        state.items.filter { it.memberCount > 0 }
            .sortedWith(compareByDescending<Space> { it.memberCount }.thenBy { it.name.lowercase(Locale.ROOT) })
            .take(3)
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EchoOutlinedButton(onClick = onCreate) { Text("New space") }
                EchoOutlinedButton(onClick = onJoinPrivate) { Text("Join a private space") }
            }
        }
        if (privateSpaces.isNotEmpty()) {
            item { Text("Your private spaces", style = MaterialTheme.typography.titleMedium) }
            items(privateSpaces, key = { "private:" + it.id }) { space ->
                Card(onClick = { onOpenSpace(space) }, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(space.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (space.description.isNotBlank()) Text(space.description, style = MaterialTheme.typography.bodySmall,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text("End-to-end encrypted", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
        if (state.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (state.failed) item {
            Text(
                if (state.items.isEmpty()) "Couldn’t reach the spaces directory."
                else "Couldn’t refresh spaces. Showing the last loaded directory.",
            )
            TextButton(onClick = onRetry) { Text("Retry") }
        }
        if (state.items.isNotEmpty()) {
            item { TextButton(onClick = onRetry, enabled = !state.loading) { Text("Refresh spaces") } }
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("Find a space") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            item {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    EchoFilterChip(
                        selected = !followingOnly,
                        onClick = { followingOnly = false },
                        label = { Text("Public") },
                    )
                    EchoFilterChip(
                        selected = followingOnly,
                        onClick = { followingOnly = true },
                        label = { Text("Following") },
                    )
                    Box {
                        EchoOutlinedButton(onClick = { sortMenuOpen = true }) { Text(sort.label) }
                        DropdownMenu(expanded = sortMenuOpen, onDismissRequest = { sortMenuOpen = false }) {
                            SpaceSort.entries.forEach { order ->
                                DropdownMenuItem(
                                    text = { Text(order.label) },
                                    onClick = {
                                        sort = order
                                        sortMenuOpen = false
                                    },
                                )
                            }
                        }
                    }
                }
            }
            if (categories.isNotEmpty()) item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        EchoFilterChip(selected = activeCategory == null, onClick = { category = null },
                            label = { Text("All categories") })
                    }
                    items(categories, key = { it }) { key ->
                        EchoFilterChip(
                            selected = activeCategory == key,
                            onClick = { category = key.takeUnless { it == activeCategory } },
                            label = { Text(categoryLabel(key)) },
                        )
                    }
                }
            }
        }

        if (!followingOnly && term.isEmpty() && activeCategory == null && sort == SpaceSort.Active &&
            featured.isNotEmpty()
        ) {
            item { Text("Featured spaces", style = MaterialTheme.typography.titleMedium) }
            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(featured, key = { it.id }) { space ->
                        Card(onClick = { onOpenSpace(space) }, modifier = Modifier.width(168.dp)) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(space.name, style = MaterialTheme.typography.titleSmall, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                                Text(spaceCount(space.memberCount, "member"), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }

        if (visible.isNotEmpty()) item {
            val title = if (followingOnly) "Following" else "Public spaces"
            Text(title + " · " + visible.size, style = MaterialTheme.typography.titleMedium)
        }
        if (visible.isEmpty() && (!state.loading || state.items.isNotEmpty()) &&
            (!state.failed || state.items.isNotEmpty())
        ) {
            item {
                Text(
                    when {
                        state.items.isEmpty() -> "No public spaces are available."
                        followingOnly && scopedSpaces.isEmpty() -> "Follow a public space to find it here."
                        else -> "No spaces match these filters."
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (term.isNotEmpty() || activeCategory != null) {
                    TextButton(onClick = { query = ""; category = null }) { Text("Clear filters") }
                }
            }
        }
        items(visible, key = { it.id }) { space ->
            SpaceDirectoryCard(
                space = space,
                following = space.id in followedIds,
                onOpen = { onOpenSpace(space) },
                onToggleFollow = { onToggleFollow(space) },
            )
        }
    }
}

@Composable
private fun SpaceDirectoryCard(
    space: Space,
    following: Boolean,
    onOpen: () -> Unit,
    onToggleFollow: () -> Unit,
) {
    Card(onClick = onOpen, modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(start = 14.dp, top = 12.dp, end = 8.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                modifier = Modifier.size(42.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.secondaryContainer,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        space.name.firstOrNull(Char::isLetterOrDigit)?.uppercaseChar()?.toString() ?: "?",
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(space.name, style = MaterialTheme.typography.titleMedium, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
                categoryKey(space.category)?.let { key ->
                    Text(categoryLabel(key), style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary)
                }
                if (space.description.isNotBlank()) {
                    Text(space.description, style = MaterialTheme.typography.bodySmall, maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                }
                Text(
                    spaceCount(space.memberCount, "member") + " · " + spaceCount(space.postCount, "post"),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onToggleFollow) { Text(if (following) "Unfollow" else "Follow") }
        }
    }
}

private fun categoryKey(raw: String?): String? =
    raw?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)

private fun categoryLabel(key: String): String =
    if (key == "movies-tv") "Movies & TV"
    else key.split('-', '_', ' ').filter(String::isNotBlank).joinToString(" ") { word ->
        word.replaceFirstChar { it.titlecase(Locale.ROOT) }
    }

internal fun spaceCount(count: Int, noun: String): String =
    count.toString() + " " + noun + if (count == 1) "" else "s"
