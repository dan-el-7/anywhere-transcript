package com.anywhere.transcript.ui.screens

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.toShape
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anywhere.transcript.transcription.JobPhase
import com.anywhere.transcript.transcription.QueueStatus
import com.anywhere.transcript.transcription.TranscriptionUiState
import com.anywhere.transcript.ui.AppViewModel
import com.anywhere.transcript.ui.components.Format
import com.anywhere.transcript.ui.components.displayName

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TranscribeScreen(
    vm: AppViewModel,
    onGoToModels: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ui by vm.uiState.collectAsStateWithLifecycle()
    val ctx = LocalContext.current

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            // The picker's grant is tied to this Activity; the queue runs in a
            // service and can outlive it (long files, user leaves the app).
            val files = uris.map { uri ->
                runCatching {
                    ctx.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                uri to (displayName(ctx, uri) ?: "audio")
            }
            vm.requestTranscribeAll(files)
        }
    }
    val pickTypes = arrayOf("audio/*", "video/*", "application/ogg", "application/x-ogg")
    // Android 13+: without this the progress notification (and its Cancel
    // button, and the "Transcript ready" alert) never shows. Ask once, right
    // before the first pick, then open the picker whatever the answer.
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        picker.launch(pickTypes)
    }
    val onPick = {
        val needsAsk = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
            androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED &&
            !ctx.getSharedPreferences("ui_flags", android.content.Context.MODE_PRIVATE).getBoolean("asked_notif", false)
        if (needsAsk) {
            ctx.getSharedPreferences("ui_flags", android.content.Context.MODE_PRIVATE).edit().putBoolean("asked_notif", true).apply()
            notifPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        } else {
            picker.launch(pickTypes)
        }
    }

    val finished = ui.phase == JobPhase.DONE || ui.phase == JobPhase.ERROR || ui.phase == JobPhase.CANCELLED
    androidx.activity.compose.BackHandler(enabled = finished) { vm.dismissResult() }
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = modifier.nestedScroll(scroll.nestedScrollConnection),
        // M3 Expressive: segmented list items (surface) sit on a surfaceContainer page
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        // draw under the gesture bar too; the scroll end pads by LocalPillPadding
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
        topBar = {
            com.anywhere.transcript.ui.components.ExpressiveTopBar(
                title = "Transcribe",
                scrollBehavior = scroll,
                // finished / failed / cancelled: an X back to the start screen,
                // so nobody has to scroll past a long transcript to leave
                navigationIcon = {
                    if (finished) {
                        IconButton(onClick = { vm.dismissResult() }, shapes = IconButtonDefaults.shapes()) {
                            Icon(painterResource(com.anywhere.transcript.R.drawable.ic_close), contentDescription = "Close")
                        }
                    }
                },
                actions = {
                    IconButton(onClick = onOpenSettings, shapes = IconButtonDefaults.shapes()) {
                        Icon(painterResource(com.anywhere.transcript.R.drawable.ic_settings), contentDescription = "Settings")
                    }
                },
            )
        },
    ) { pad ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            when (ui.phase) {
                JobPhase.IDLE -> IdleContent(vm, onGoToModels, onPick)
                JobPhase.PREPARING, JobPhase.DECODING, JobPhase.TRANSCRIBING -> ProgressContent(vm, ui, onPick)
                JobPhase.DONE -> ResultContent(vm)
                JobPhase.ERROR -> {
                    ErrorContent(ui, onGoToModels) { vm.dismissResult() }
                    BatchSummary(vm)
                }
                JobPhase.CANCELLED -> {
                    CancelledContent(vm)
                    BatchSummary(vm)
                }
            }
            Spacer(Modifier.height(24.dp + com.anywhere.transcript.ui.components.LocalPillPadding.current))
        }
    }
}

@Composable
private fun IdleContent(vm: AppViewModel, onGoToModels: () -> Unit, onPick: () -> Unit) {
    val summary = com.anywhere.transcript.ui.components.rememberEngineSummary(vm)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 32.dp, bottom = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        com.anywhere.transcript.ui.components.IconBadge(
            com.anywhere.transcript.R.drawable.ic_wave,
            size = 112.dp,
            shape = MaterialShapes.Cookie9Sided.toShape(),
        )
        Spacer(Modifier.height(4.dp))
        Text("Turn speech into text", style = MaterialTheme.typography.headlineMediumEmphasized, textAlign = TextAlign.Center)
        Text(
            "Pick one recording or several, or share them from any app. Nothing leaves your phone.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
    }

    val h = ButtonDefaults.MediumContainerHeight
    Button(
        onClick = onPick,
        shapes = ButtonDefaults.shapesFor(h),
        contentPadding = ButtonDefaults.contentPaddingFor(h, hasStartIcon = true),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = h),
    ) {
        Icon(
            painterResource(com.anywhere.transcript.R.drawable.ic_pick),
            contentDescription = null,
            modifier = Modifier.size(ButtonDefaults.iconSizeFor(h)),
        )
        Spacer(Modifier.width(ButtonDefaults.iconSpacingFor(h)))
        Text("Choose files", style = ButtonDefaults.textStyleFor(h))
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        com.anywhere.transcript.ui.components.EngineRow(summary, onClick = onGoToModels)
        if (summary.slowHint) {
            Text(
                "Large models are slow on the CPU. Small · q8_0 is several times faster.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

@Composable
private fun ProgressContent(vm: AppViewModel, ui: com.anywhere.transcript.transcription.TranscriptionUiState, onPick: () -> Unit) {
    val queue by vm.queue.collectAsStateWithLifecycle()
    val pending = queue.count { it.status == com.anywhere.transcript.transcription.QueueStatus.PENDING }
    val phaseLabel = when {
        ui.translating -> "Translating to English…"
        else -> when (ui.phase) {
            JobPhase.PREPARING -> "Loading model…"
            JobPhase.DECODING -> "Decoding audio…"
            else -> "Transcribing…"
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(ui.fileName, style = MaterialTheme.typography.titleMedium)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (ui.progress >= 0f) {
                    LinearWavyProgressIndicator(
                        progress = { ui.progress },
                        modifier = Modifier.fillMaxWidth().weight(1f),
                    )
                    Text("${(ui.progress * 100).toInt()}%", style = MaterialTheme.typography.labelLarge)
                } else {
                    LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
            // refresh the estimate every second while transcribing
            var now by remember { mutableStateOf(android.os.SystemClock.elapsedRealtime()) }
            androidx.compose.runtime.LaunchedEffect(ui.jobId) {
                while (true) {
                    kotlinx.coroutines.delay(1000)
                    now = android.os.SystemClock.elapsedRealtime()
                }
            }
            val eta = ui.etaMs(now)
            Text(
                if (eta != null && ui.phase == JobPhase.TRANSCRIBING && !ui.translating) "$phaseLabel  ·  about ${Format.duration(eta)} left" else phaseLabel,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    if (ui.partialText.isNotBlank()) {
        SelectionContainer {
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(
                    ui.partialText,
                    modifier = Modifier.padding(20.dp),
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
        }
    }

    var peekId by remember { mutableStateOf<Long?>(null) }
    if (queue.size > 1) QueueCard(queue, onRemove = vm::removeFromQueue, onOpen = { peekId = it })
    peekId?.let { id -> FinishedTranscriptDialog(vm, id) { peekId = null } }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { vm.cancel() }, shapes = ButtonDefaults.shapes(), modifier = Modifier.weight(1f)) {
            Text(if (pending > 0) "Skip this file" else "Cancel")
        }
        if (pending > 0) {
            OutlinedButton(onClick = { vm.cancelAll() }, shapes = ButtonDefaults.shapes(), modifier = Modifier.weight(1f)) {
                Text("Stop all")
            }
        }
    }
    TextButton(onClick = onPick, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth()) {
        Text("Add more files")
    }
}

/** The batch as a segmented list, one item per file: waiting, running, done or failed. */
@Composable
private fun QueueCard(
    queue: List<com.anywhere.transcript.transcription.QueueItem>,
    onRemove: (Long) -> Unit,
    selectedHistoryId: Long? = null,
    onOpen: (historyId: Long) -> Unit,
) {
    val done = queue.count { it.finished }
    Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
        com.anywhere.transcript.ui.components.SectionLabel(
            "Queue · $done of ${queue.size} done",
            Modifier.padding(bottom = 6.dp),
        )
        queue.forEachIndexed { i, item -> QueueRow(item, i, queue.size, selectedHistoryId, onRemove, onOpen) }
    }
}

@Composable
private fun QueueRow(
    item: com.anywhere.transcript.transcription.QueueItem,
    index: Int,
    count: Int,
    selectedHistoryId: Long?,
    onRemove: (Long) -> Unit,
    onOpen: (historyId: Long) -> Unit,
) {
    val historyId = item.historyId.takeIf { item.status == QueueStatus.DONE }
    val sub = when (item.status) {
        QueueStatus.DONE -> item.lengthLabel.ifEmpty { "${item.words} words" } + if (historyId != null) " · tap to view" else ""
        QueueStatus.FAILED -> item.error ?: "Failed"
        QueueStatus.CANCELLED -> "Skipped"
        QueueStatus.RUNNING -> "Transcribing"
        QueueStatus.PENDING -> "Waiting"
    }
    SegmentedListItem(
        selected = historyId != null && historyId == selectedHistoryId,
        onClick = { historyId?.let(onOpen) },
        enabled = historyId != null || item.status == QueueStatus.PENDING,
        shapes = com.anywhere.transcript.ui.components.segmented(index, count),
        leadingContent = {
            Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                when (item.status) {
                    QueueStatus.RUNNING -> androidx.compose.material3.CircularWavyProgressIndicator(Modifier.size(22.dp))
                    QueueStatus.DONE -> Icon(painterResource(com.anywhere.transcript.R.drawable.ic_check), "Done", tint = MaterialTheme.colorScheme.primary)
                    QueueStatus.FAILED -> Icon(painterResource(com.anywhere.transcript.R.drawable.ic_close), "Failed", tint = MaterialTheme.colorScheme.error)
                    QueueStatus.CANCELLED -> Icon(painterResource(com.anywhere.transcript.R.drawable.ic_close), "Skipped", tint = MaterialTheme.colorScheme.outline)
                    QueueStatus.PENDING -> Box(
                        Modifier
                            .size(8.dp)
                            .background(MaterialTheme.colorScheme.outline, androidx.compose.foundation.shape.CircleShape),
                    )
                }
            }
        },
        supportingContent = {
            Text(
                sub,
                color = if (item.status == QueueStatus.FAILED) MaterialTheme.colorScheme.error else androidx.compose.ui.graphics.Color.Unspecified,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        },
        trailingContent = if (item.status == QueueStatus.PENDING) {
            {
                IconButton(onClick = { onRemove(item.id) }, shapes = IconButtonDefaults.shapes()) {
                    Icon(painterResource(com.anywhere.transcript.R.drawable.ic_close), "Remove from queue")
                }
            }
        } else null,
    ) {
        Text(item.name, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}

@Composable
private fun ResultContent(vm: AppViewModel) {
    val ui by vm.uiState.collectAsStateWithLifecycle()
    val queue by vm.queue.collectAsStateWithLifecycle()
    val latest = ui.result ?: return
    // which finished file of the batch is shown: the latest, or one tapped in the queue
    var selectedId by remember(ui.jobId) { mutableStateOf(latest.historyId) }
    val history by vm.history.collectAsStateWithLifecycle(initialValue = emptyList())
    val result = remember(selectedId, history, latest) {
        selectedId?.takeIf { it != latest.historyId }
            ?.let { id -> history.firstOrNull { it.id == id }?.toResult() }
            ?: latest
    }
    val isLatest = result === latest
    if (queue.size > 1) QueueCard(queue, onRemove = vm::removeFromQueue, selectedHistoryId = selectedId, onOpen = { selectedId = it })
    var showTimestamps by remember { mutableStateOf(false) }
    // translated results keep the original; the translate icon flips between them
    var showOriginal by remember(result) { mutableStateOf(false) }
    val shownText = if (showOriginal) result.originalText ?: result.text else result.text
    val shownSegments = if (showOriginal && result.originalText != null) result.originalSegments else result.segments
    var copied by remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(copied) {
        if (copied) {
            kotlinx.coroutines.delay(2000)
            copied = false
        }
    }
    val lengthLabel = remember(shownText) { com.anywhere.transcript.transcription.TranscriptFormat.lengthLabel(shownText) }

    val displayText = remember(shownText, shownSegments, showTimestamps) {
        if (!showTimestamps || shownSegments.isEmpty()) {
            shownText
        } else {
            com.anywhere.transcript.transcription.TranscriptFormat.timestamped(shownText, shownSegments)
        }
    }

    // header: what this is, at a glance
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            result.fileName,
            style = MaterialTheme.typography.titleLarge,
            maxLines = 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
        Text(
            listOf(
                Format.duration(result.audioDurationMs),
                lengthLabel,
                "done in ${Format.duration(result.processingMs)}",
            ).joinToString("  ·  "),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "${result.modelLabel} · ${result.backend}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Button(
            shapes = ButtonDefaults.shapes(),
            onClick = {
                vm.copyToClipboard(displayText)
                copied = true
            },
            enabled = displayText.isNotBlank(),
            modifier = Modifier.weight(1f),
        ) {
            Icon(
                painterResource(if (copied) com.anywhere.transcript.R.drawable.ic_check else com.anywhere.transcript.R.drawable.ic_copy),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(if (copied) "Copied" else "Copy")
        }
        androidx.compose.material3.FilledTonalButton(
            shapes = ButtonDefaults.shapes(),
            onClick = { vm.shareText(displayText) },
            enabled = displayText.isNotBlank(),
            modifier = Modifier.weight(1f),
        ) {
            Icon(painterResource(com.anywhere.transcript.R.drawable.ic_share), contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Share")
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (shownSegments.isNotEmpty()) {
            androidx.compose.material3.FilterChip(
                selected = showTimestamps,
                onClick = { showTimestamps = !showTimestamps },
                label = { Text("Timestamps") },
                leadingIcon = if (showTimestamps) {
                    { Icon(painterResource(com.anywhere.transcript.R.drawable.ic_check), null, Modifier.size(18.dp)) }
                } else null,
            )
        } else {
            Spacer(Modifier.width(1.dp))
        }
        com.anywhere.transcript.ui.components.SaveAsButton(
            fileName = result.fileName,
            text = shownText,
            segments = shownSegments,
            audioDurationMs = result.audioDurationMs,
            onSave = { uri, content -> vm.saveTranscript(uri, content) },
            outlined = false,
        )
    }

    SelectionContainer {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(Modifier.padding(start = 20.dp, end = 8.dp, top = if (result.originalText != null) 8.dp else 20.dp, bottom = 20.dp)) {
                if (result.originalText != null) {
                    com.anywhere.transcript.ui.components.TranslatedHeader("Transcript", showOriginal, onToggle = { showOriginal = !showOriginal })
                }
                Text(
                    displayText.ifBlank { "No speech was detected in this file." },
                    modifier = Modifier.padding(end = 12.dp),
                    style = MaterialTheme.typography.bodyLarge.copy(lineHeight = MaterialTheme.typography.bodyLarge.lineHeight * 1.1f),
                    color = if (displayText.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }

    when {
        !isLatest -> Unit
        ui.exportedAs != null -> Text(
            "Auto-exported as ${ui.exportedAs}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
        )
        ui.error != null -> Text(
            ui.error!!,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }

    OutlinedButton(onClick = { vm.dismissResult() }, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth()) {
        Text(if (queue.size > 1) "Done" else "Transcribe another file")
    }
}

@Composable
private fun ErrorContent(
    ui: com.anywhere.transcript.transcription.TranscriptionUiState,
    onGoToModels: () -> Unit,
    onDismiss: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(if (ui.modelMissing) "A model is needed first" else "Transcription failed", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onErrorContainer)
            Text(ui.error ?: "Unknown error", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer)
            if (ui.fileName.isNotEmpty()) {
                Text(ui.fileName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }
    }
    if (ui.modelMissing) {
        Button(onClick = onGoToModels, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth()) {
            Text("Open Models")
        }
    }
    TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth()) {
        Text("Dismiss")
    }
}

@Composable
private fun CancelledContent(vm: AppViewModel) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Cancelled", style = MaterialTheme.typography.titleMedium)
            Text("The transcription was cancelled.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    Button(onClick = { vm.dismissResult() }, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth()) {
        Text("OK")
    }
}

private fun com.anywhere.transcript.data.db.HistoryEntry.toResult() =
    com.anywhere.transcript.transcription.TranscriptResult(
        text = text,
        segments = com.anywhere.transcript.transcription.TranscriptFormat.decodeSegments(segmentsJson),
        fileName = fileName,
        modelId = modelId,
        modelLabel = modelLabel,
        backend = backend,
        language = language,
        audioDurationMs = audioDurationMs,
        processingMs = processingMs,
        historyId = id,
        originalText = originalText,
        originalSegments = com.anywhere.transcript.transcription.TranscriptFormat.decodeSegments(originalSegmentsJson),
    )

/** A finished file's transcript, opened from the queue while the rest of the batch runs. */
@Composable
private fun FinishedTranscriptDialog(vm: AppViewModel, historyId: Long, onDismiss: () -> Unit) {
    val history by vm.history.collectAsStateWithLifecycle(initialValue = emptyList())
    val entry = history.firstOrNull { it.id == historyId } ?: return
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(entry.fileName, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
        text = {
            SelectionContainer {
                Text(
                    entry.text.ifBlank { "No speech was detected in this file." },
                    modifier = Modifier
                        .heightIn(max = 380.dp)
                        .verticalScroll(rememberScrollState()),
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.copyToClipboard(entry.text) }, shapes = ButtonDefaults.shapes()) { Text("Copy") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { vm.shareText(entry.text) }, shapes = ButtonDefaults.shapes()) { Text("Share") }
                TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) { Text("Close") }
            }
        },
    )
}

/** The batch list under an error or cancel, so files that already finished stay reachable. */
@Composable
private fun BatchSummary(vm: AppViewModel) {
    val queue by vm.queue.collectAsStateWithLifecycle()
    if (queue.size <= 1) return
    var peekId by remember { mutableStateOf<Long?>(null) }
    QueueCard(queue, onRemove = vm::removeFromQueue, onOpen = { peekId = it })
    peekId?.let { id -> FinishedTranscriptDialog(vm, id) { peekId = null } }
}
