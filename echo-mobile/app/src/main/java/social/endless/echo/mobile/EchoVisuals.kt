package social.endless.echo.mobile

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import kotlin.math.roundToInt
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.Alignment
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** Faint scan lines. One repeating tile, so cost does not grow with the area covered. */
internal fun Modifier.echoLines(color: Color): Modifier = if (color.alpha == 0f) this else drawWithCache {
    val step = 3.dp.toPx().roundToInt().coerceAtLeast(2)
    val line = 1.dp.toPx().roundToInt().coerceIn(1, step - 1)
    val tile = ImageBitmap(1, step)
    Canvas(tile).drawRect(0f, 0f, 1f, line.toFloat(), Paint().apply { this.color = color })
    val brush = ShaderBrush(ImageShader(tile, TileMode.Repeated, TileMode.Repeated))
    onDrawBehind { drawRect(brush) }
}

/**
 * For labels in rows that cannot grow or wrap, such as bottom tabs. They still follow the
 * device font size, up to the point where neighbouring labels would cut each other off.
 */
@Composable
internal fun FixedRowText(content: @Composable () -> Unit) {
    val density = LocalDensity.current
    CompositionLocalProvider(
        LocalDensity provides Density(density.density, density.fontScale.coerceAtMost(1.15f)), content = content,
    )
}

/** Status or empty-state line with an optional action. */
@Composable
internal fun EchoNotice(text: String, action: String? = null, onAction: () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(text, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium)
        if (action != null) TextButton(onClick = onAction) { Text(action) }
    }
}

internal fun plural(count: Long, noun: String): String =
    java.text.NumberFormat.getIntegerInstance().format(count) + " " + noun + if (count == 1L) "" else "s"

internal fun ageLabel(time: Long, now: Long = System.currentTimeMillis()): String =
    // Clocks differ between devices, so a new post can look slightly as if from the future.
    if (time > now - 60_000) "Just now"
    else android.text.format.DateUtils.getRelativeTimeSpanString(
        time, now, android.text.format.DateUtils.MINUTE_IN_MILLIS,
    ).toString()

internal fun remainingLabel(millis: Long): String {
    val minutes = millis / 60_000
    return when {
        millis <= 0 -> "Ended"
        minutes >= 1_440 -> "${minutes / 1_440}d left"
        minutes >= 60 -> "${minutes / 60}h ${minutes % 60}m left"
        minutes >= 1 -> "${minutes}m left"
        else -> "<1m left"
    }
}

@Composable
internal fun EchoPanel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    OutlinedCard(
        modifier = modifier,
        shape = RoundedCornerShape(7.dp),
        colors = CardDefaults.outlinedCardColors(containerColor = colors.surface),
        border = BorderStroke(1.dp, colors.outlineVariant),
        content = content,
    )
}

internal val EchoControlShape = RoundedCornerShape(5.dp)

@Composable
internal fun EchoButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    Button(onClick, modifier, enabled = enabled, shape = EchoControlShape, content = content)
}

@Composable
internal fun EchoOutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    OutlinedButton(
        onClick, modifier, enabled = enabled, shape = EchoControlShape,
        border = BorderStroke(1.dp, if (enabled) colors.outline else colors.outlineVariant),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.onSurfaceVariant),
        contentPadding = contentPadding, content = content,
    )
}

@Composable
internal fun EchoFilterChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    FilterChip(
        selected = selected, onClick = onClick, label = label, modifier = modifier, shape = EchoControlShape,
        colors = FilterChipDefaults.filterChipColors(
            labelColor = colors.onSurfaceVariant,
            selectedContainerColor = colors.primary,
            selectedLabelColor = colors.onPrimary,
        ),
        border = BorderStroke(1.dp, if (selected) colors.primary else colors.outlineVariant),
    )
}
