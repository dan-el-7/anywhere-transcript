package com.anywhere.transcript.ui.screens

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
import androidx.compose.material3.TopAppBar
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

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("History") },
                actions = {
                    if (history.isNotEmpty()) {
                        TextButton(onClick = { confirmClear = true }) { Text("Clear all") }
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
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 4.dp),
                        singleLine = true,
                        placeholder = { Text("Search transcripts") },
                        trailingIcon = {
                            if (query.isNotEmpty()) {
                                IconButton(onClick = { query = "" }) {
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
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(filtered, key = { it.id }) { entry ->
                        HistoryCard(
                            entry = entry,
                            onOpen = { detailId = entry.id },
                            onCopy = { vm.copyToClipboard(entry.text) },
                            onDelete = { vm.deleteHistory(entry) },
                        )
                    }
                    item { Spacer(Modifier.height(32.dp)) }
                }
            }
        }
    }

    detail?.let { entry ->
        val segments = remember(entry.id) {
            com.anywhere.transcript.transcription.TranscriptFormat.decodeSegments(entry.segmentsJson)
        }
        var withTimestamps by rememberSaveable(entry.id) { mutableStateOf(false) }
        val shown = if (withTimestamps) {
            com.anywhere.transcript.transcription.TranscriptFormat.timestamped(entry.text, segments)
        } else entry.text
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
                    com.anywhere.transcript.ui.components.SaveAsButton(
                        fileName = entry.fileName,
                        text = entry.text,
                        segments = segments,
                        audioDurationMs = entry.audioDurationMs,
                        onSave = { uri, content -> vm.saveTranscript(uri, content) },
                        outlined = false,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { vm.copyToClipboard(shown) }) { Text("Copy") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { vm.shareText(shown) }) { Text("Share") }
                    TextButton(onClick = { detailId = null }) { Text("Close") }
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
                TextButton(onClick = {
                    vm.clearHistory()
                    confirmClear = false
                    query = ""
                }) { Text("Delete all") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun HistoryCard(
    entry: HistoryEntry,
    onOpen: () -> Unit,
    onCopy: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth(), onClick = onOpen) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        entry.fileName,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "${Format.stamp(entry.createdAt)} · ${Format.duration(entry.audioDurationMs)} · ${entry.modelLabel}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row {
                    IconButton(onClick = onCopy) {
                        Icon(painterResource(R.drawable.ic_copy), contentDescription = "Copy transcript")
                    }
                    IconButton(onClick = onDelete) {
                        Icon(painterResource(R.drawable.ic_delete), contentDescription = "Delete transcript")
                    }
                }
            }
            Text(
                entry.text.ifBlank { "(No speech detected)" },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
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
        Icon(
            painter = painterResource(R.drawable.ic_history),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        Text("No transcripts yet", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            "Transcribe a file or a recording and it will show up here.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
