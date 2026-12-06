package com.anywhere.transcript.ui.screens

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.toShape
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anywhere.transcript.R
import com.anywhere.transcript.data.db.HistoryEntry
import com.anywhere.transcript.ui.AppViewModel
import com.anywhere.transcript.ui.components.Format

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(vm: AppViewModel, modifier: Modifier = Modifier) {
    val history by vm.history.collectAsStateWithLifecycle(initialValue = emptyList())
    var detailId by rememberSaveable { mutableStateOf<Long?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }

    val filtered = remember(history, query) {
        val q = query.trim()
        if (q.isEmpty()) history
        else history.filter { it.text.contains(q, ignoreCase = true) || it.fileName.contains(q, ignoreCase = true) }
    }
    // look the entry up by id so the dialog survives rotation and closes
    // by itself if the entry is deleted
    val detail = detailId?.let { id -> history.firstOrNull { it.id == id } }

    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = modifier.nestedScroll(scroll.nestedScrollConnection),
        // M3 Expressive: segmented list items (surface) sit on a surfaceContainer page
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        // draw under the gesture bar too; the scroll end pads by LocalPillPadding
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
        topBar = {
            com.anywhere.transcript.ui.components.ExpressiveTopBar(
                title = "History",
                subtitle = if (history.isNotEmpty()) "${history.size} transcripts" else null,
                scrollBehavior = scroll,
                actions = {
                    if (history.isNotEmpty()) {
                        TextButton(onClick = { confirmClear = true }, shapes = ButtonDefaults.shapes()) { Text("Clear all") }
                    }
                },
            )
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            if (history.isEmpty()) {
                EmptyHistory()
            } else {
                if (history.size > 3) {
                    androidx.compose.material3.TextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        singleLine = true,
                        shape = androidx.compose.foundation.shape.CircleShape,
                        colors = androidx.compose.material3.TextFieldDefaults.colors(
                            focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                            unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        ),
                        placeholder = { Text("Search transcripts") },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_search), contentDescription = null) },
                        trailingIcon = {
                            if (query.isNotEmpty()) {
                                IconButton(onClick = { query = "" }, shapes = IconButtonDefaults.shapes()) {
                                    Icon(painterResource(R.drawable.ic_close), contentDescription = "Clear search")
                                }
                            }
                        },
                    )
                }
                if (filtered.isEmpty()) {
                    Text(
                        "No transcripts match “${query.trim()}”.",
                        modifier = Modifier.padding(20.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
                ) {
                    filtered.groupBy { dayLabel(it.createdAt) }.forEach { (day, entries) ->
                        item(key = "day-$day") {
                            // label spacing lives on the label, list items keep the 2dp segmented gap
                            com.anywhere.transcript.ui.components.SectionLabel(
                                day,
                                Modifier.padding(top = 10.dp, bottom = 6.dp),
                            )
                        }
                        itemsIndexed(entries, key = { _, e -> e.id }) { i, entry ->
                            HistoryCard(
                                entry = entry,
                                shapes = ListItemDefaults.segmentedShapes(index = i, count = entries.size),
                                onOpen = { detailId = entry.id },
                            )
                        }
                    }
                    item { Spacer(Modifier.height(32.dp + com.anywhere.transcript.ui.components.LocalPillPadding.current)) }
                }
            }
        }
    }

    detail?.let { entry ->
        val segments = remember(entry.id) {
            com.anywhere.transcript.transcription.TranscriptFormat.decodeSegments(entry.segmentsJson)
        }
        val originalSegments = remember(entry.id) {
            com.anywhere.transcript.transcription.TranscriptFormat.decodeSegments(entry.originalSegmentsJson)
        }
        var withTimestamps by rememberSaveable(entry.id) { mutableStateOf(false) }
        var showOriginal by rememberSaveable(entry.id) { mutableStateOf(false) }
        val baseText = if (showOriginal) entry.originalText ?: entry.text else entry.text
        val baseSegments = if (showOriginal && entry.originalText != null) originalSegments else segments
        val shown = if (withTimestamps && baseSegments.isNotEmpty()) {
            com.anywhere.transcript.transcription.TranscriptFormat.timestamped(baseText, baseSegments)
        } else baseText
        AlertDialog(
            onDismissRequest = { detailId = null },
            title = {
                Column {
                    Text(entry.fileName, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        "${Format.stamp(entry.createdAt)} · ${Format.duration(entry.audioDurationMs)} · ${entry.modelLabel}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (entry.originalText != null) {
                        com.anywhere.transcript.ui.components.TranslatedHeader("Transcript", showOriginal, onToggle = { showOriginal = !showOriginal })
                    }
                    if (segments.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Timestamps", style = MaterialTheme.typography.bodyMedium)
                            androidx.compose.material3.Switch(checked = withTimestamps, onCheckedChange = { withTimestamps = it })
                        }
                    }
                    SelectionContainer {
                        Text(
                            shown.ifBlank { "(No speech detected)" },
                            modifier = Modifier
                                .heightIn(max = 380.dp)
                                .verticalScroll(rememberScrollState()),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        com.anywhere.transcript.ui.components.SaveAsButton(
                            fileName = entry.fileName,
                            text = baseText,
                            segments = baseSegments,
                            audioDurationMs = entry.audioDurationMs,
                            onSave = { uri, content -> vm.saveTranscript(uri, content) },
                            outlined = false,
                        )
                        TextButton(
                            shapes = ButtonDefaults.shapes(),
                            onClick = {
                                detailId = null
                                vm.deleteHistory(entry)
                            },
                            colors = androidx.compose.material3.ButtonDefaults.textButtonColors(
                                contentColor = MaterialTheme.colorScheme.error,
                            ),
                        ) { Text("Delete") }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { vm.copyToClipboard(shown) }, shapes = ButtonDefaults.shapes()) { Text("Copy") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { vm.shareText(shown) }, shapes = ButtonDefaults.shapes()) { Text("Share") }
                    TextButton(onClick = { detailId = null }, shapes = ButtonDefaults.shapes()) { Text("Close") }
                }
            },
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear all history?") },
            text = { Text("All ${history.size} transcripts will be deleted. This can't be undone.") },
            confirmButton = {
                TextButton(shapes = ButtonDefaults.shapes(), onClick = {
                    vm.clearHistory()
                    confirmClear = false
                    query = ""
                }) { Text("Delete all") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }, shapes = ButtonDefaults.shapes()) { Text("Cancel") }
            },
        )
    }
}

/** "Today", "Yesterday", or the date. */
private fun dayLabel(ms: Long): String {
    val cal = java.util.Calendar.getInstance()
    fun key(c: java.util.Calendar) = c.get(java.util.Calendar.YEAR) * 1000 + c.get(java.util.Calendar.DAY_OF_YEAR)
    val today = key(cal)
    cal.add(java.util.Calendar.DAY_OF_YEAR, -1)
    val yesterday = key(cal)
    cal.timeInMillis = ms
    return when (key(cal)) {
        today -> "Today"
        yesterday -> "Yesterday"
        else -> java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(ms))
    }
}

@Composable
private fun HistoryCard(entry: HistoryEntry, shapes: ListItemShapes, onOpen: () -> Unit) {
    SegmentedListItem(
        onClick = onOpen,
        shapes = shapes,
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    entry.text.ifBlank { "No speech detected" },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    // the day is already in the section header: show the time of day
                    "${java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(entry.createdAt))} · ${entry.modelLabel}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        trailingContent = {
            Text(Format.duration(entry.audioDurationMs), style = MaterialTheme.typography.labelMedium)
        },
    ) {
        Text(entry.fileName, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun EmptyHistory() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        com.anywhere.transcript.ui.components.IconBadge(
            R.drawable.ic_history,
            size = 112.dp,
            shape = androidx.compose.material3.MaterialShapes.SoftBurst.toShape(),
        )
        Spacer(Modifier.height(16.dp))
        Text("No transcripts yet", style = MaterialTheme.typography.titleLargeEmphasized)
        Spacer(Modifier.height(4.dp))
        Text(
            "Transcribe a file or a recording and it will show up here.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
}
