package social.endless.echo.mobile

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import social.endless.echo.mobile.core.Job
import social.endless.echo.mobile.core.JobState
import social.endless.echo.mobile.core.Receipt

/** The poll as this person should see it: with their vote counted and results they have unlocked. */
internal fun afterVoting(entry: FeedEntry, receipt: Receipt?, job: Job?, loadedAt: Long): FeedEntry {
    if (receipt == null) return entry
    val counts = entry.results ?: entry.resultsAfterVoting
        ?: return entry.copy(resultsStatus = entry.resultsStatus ?: "Results are currently unavailable.")
    // The loaded numbers include the vote once the relay had it before they were read.
    val included = receipt.at < loadedAt && (job == null || job.state == JobState.Sent)
    val results = if (included) counts else counts.mapIndexed { index, tally ->
        if (entry.optionIds.getOrNull(index) in receipt.optionIds) tally.copy(votes = tally.votes + 1) else tally
    }
    return entry.copy(results = results, resultsStatus = null)
}

internal fun canVote(entry: FeedEntry, receipt: Receipt?, now: Long = System.currentTimeMillis()): Boolean =
    entry.kind == "poll" && receipt == null && !entry.partial && (entry.voting == Voting.Open || entry.voting == Voting.Work) &&
        entry.optionIds.size == entry.options.size && entry.options.size >= 2 && (entry.expiresAt <= 0 || entry.expiresAt > now)

@Composable
internal fun VotePanel(entry: FeedEntry, onVote: (List<Int>) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    var chosen by rememberSaveable(entry.key) { mutableStateOf(arrayListOf<Int>()) }
    Column(Modifier.fillMaxWidth().padding(start = 12.dp, top = 10.dp, end = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Column(if (entry.multipleChoices) Modifier else Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            entry.options.forEachIndexed { index, option ->
                val selected = index in chosen
                val shape = RoundedCornerShape(10.dp)
                fun pick() {
                    haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                    chosen = if (!entry.multipleChoices) arrayListOf(index)
                    else ArrayList(if (selected) chosen - index else chosen + index)
                }
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(shape)
                        .border(1.dp, if (selected) colors.primary else colors.outline, shape)
                        .then(
                            if (entry.multipleChoices) Modifier.toggleable(selected, role = Role.Checkbox) { pick() }
                            else Modifier.selectable(selected, role = Role.RadioButton) { pick() },
                        ).padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (entry.multipleChoices) Checkbox(selected, onCheckedChange = null) else RadioButton(selected, onClick = null)
                    Text(option, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
        EchoButton(
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                onVote(chosen.sorted())
            },
            modifier = Modifier.fillMaxWidth(), enabled = chosen.isNotEmpty(),
        ) { Text(if (chosen.size > 1) "Vote for ${chosen.size} options" else "Vote") }
        Text("A vote can’t be changed. You get a receipt that only this phone knows.",
            color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
internal fun ReceiptPanel(receipt: Receipt, job: Job?, onRetry: (Job) -> Unit, onDiscard: (Job) -> Unit, onCopy: () -> Unit) {
    EchoPanel(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("You voted: " + receipt.choice, style = MaterialTheme.typography.titleSmall)
            if (job != null && job.state != JobState.Sent) JobStatus(job, onRetry, onDiscard)
            else Text("Your vote is stored on the relay.", color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium)
            EchoOutlinedButton(onClick = onCopy) { Text("Copy receipt code") }
        }
    }
}
