package com.anywhere.transcript.ui.screens

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.clickable
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.toShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.semantics.Role
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.animation.core.animateFloat
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anywhere.transcript.R
import com.anywhere.transcript.transcription.JobPhase
import com.anywhere.transcript.ui.AppViewModel
import com.anywhere.transcript.ui.components.Format

/**
 * Record tab: live on-device transcription while speaking. Text streams in
 * every few seconds (QNN keeps up ~5× realtime); when the take stops, the
 * full recording is re-transcribed with full context and lands in History
 * like any shared file.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecordScreen(vm: AppViewModel, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val rec by vm.recordState.collectAsStateWithLifecycle()
    val ui by vm.uiState.collectAsStateWithLifecycle()
    val takeJobId by vm.takeJobId.collectAsStateWithLifecycle()
    // the bus is shared with the Transcribe tab: only show the final pass of
    // THIS screen's last take, never some other file's job
    val takeUi = ui.takeIf { takeJobId != null && it.jobId == takeJobId }
    val finalPassRunning = takeUi != null &&
        (takeUi.phase == JobPhase.PREPARING || takeUi.phase == JobPhase.DECODING || takeUi.phase == JobPhase.TRANSCRIBING)
    var micDenied by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }

    fun hasMic(): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        micDenied = !granted
        if (granted) vm.startRecording()
    }

    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = modifier.nestedScroll(scroll.nestedScrollConnection),
        // M3 Expressive: segmented list items (surface) sit on a surfaceContainer page
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        // draw under the gesture bar too; the scroll end pads by LocalPillPadding
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
        topBar = { com.anywhere.transcript.ui.components.ExpressiveTopBar(title = "Record", scrollBehavior = scroll) },
    ) { pad ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            when {
                rec.error != null -> ErrorCard(rec.error!!, rec.modelMissing, onGoToModels = { vm.goToModels.value = true })
                micDenied && !hasMic() && !rec.recording -> MicDeniedCard()
            }

            if (!finalPassRunning) {
                RecordHero(
                    rec = rec,
                    again = takeUi?.phase == JobPhase.DONE,
                    onStart = { if (hasMic()) vm.startRecording() else permLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                    onStop = { vm.stopRecording() },
                )
            }
            if (!rec.recording && !rec.preloading && !finalPassRunning && takeUi?.phase != JobPhase.DONE) {
                com.anywhere.transcript.ui.components.EngineRow(
                    com.anywhere.transcript.ui.components.rememberEngineSummary(vm),
                    onClick = { vm.goToModels.value = true },
                )
            }

            // live text (during recording) / final result note (after)
            if (rec.recording && rec.liveText.isNotBlank()) {
                SelectionContainer {
                    Card(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge) {
                        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Live transcript", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                            Text(rec.liveText, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            }

            // after stop: the final pass runs in-process; show its state here
            if (!rec.recording && rec.error == null && takeUi != null) {
                when (takeUi.phase) {
                    JobPhase.PREPARING, JobPhase.DECODING, JobPhase.TRANSCRIBING -> {
                        Card(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge) {
                            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text("Finishing the take", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "Transcribing the full ${Format.duration(rec.elapsedMs)} recording with complete context…",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (takeUi.progress > 0f) {
                                    androidx.compose.material3.LinearWavyProgressIndicator(
                                        progress = { takeUi.progress },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                } else {
                                    androidx.compose.material3.LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                                }
                            }
                        }
                        // keep the live text visible while the final pass runs
                        if (rec.liveText.isNotBlank()) {
                            SelectionContainer {
                                Card(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge) {
                                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text("Live transcript", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                                        Text(rec.liveText, style = MaterialTheme.typography.bodyLarge)
                                    }
                                }
                            }
                        }
                        OutlinedButton(onClick = { vm.cancel() }, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth()) {
                            Text("Cancel")
                        }
                    }
                    JobPhase.DONE -> takeUi.result?.let { result ->
                        var showOriginal by remember(result) { mutableStateOf(false) }
                        val shownText = if (showOriginal) result.originalText ?: result.text else result.text
                        SelectionContainer {
                            Card(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge) {
                                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (result.originalText != null) {
                                        com.anywhere.transcript.ui.components.TranslatedHeader("Full transcript", showOriginal, onToggle = { showOriginal = !showOriginal })
                                    } else {
                                        Text("Full transcript", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                                    }
                                    Text(
                                        shownText.ifBlank { "No speech was detected in this take." },
                                        style = MaterialTheme.typography.bodyLarge,
                                    )
                                    Text(
                                        "${Format.duration(result.audioDurationMs)} · ${result.modelLabel} · ${result.backend} · saved to History",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        if (shownText.isNotBlank()) {
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Button(onClick = { vm.copyToClipboard(shownText) }, shapes = ButtonDefaults.shapes(), modifier = Modifier.weight(1f)) {
                                    Text("Copy")
                                }
                                OutlinedButton(onClick = { vm.shareText(shownText) }, shapes = ButtonDefaults.shapes(), modifier = Modifier.weight(1f)) {
                                    Text("Share")
                                }
                            }
                        }
                        TextButton(onClick = { vm.dismissResult() }, shapes = ButtonDefaults.shapes(), modifier = Modifier.fillMaxWidth()) {
                            Text("Clear")
                        }
                    }
                    JobPhase.ERROR -> ErrorCard(
                        takeUi.error ?: "Unknown error",
                        takeUi.modelMissing,
                        onGoToModels = { vm.goToModels.value = true },
                        title = "Couldn't finish the take",
                    )
                    JobPhase.CANCELLED -> Text(
                        "Final pass cancelled — the live text above is what was captured.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    JobPhase.IDLE -> Unit
                }
            }

            Spacer(Modifier.height(24.dp + com.anywhere.transcript.ui.components.LocalPillPadding.current))
        }
    }
}

/**
 * Centre of the Record tab: one big round button (mic / stop), the timer
 * while recording, and a single line saying what happens next.
 */
@Composable
private fun RecordHero(
    rec: com.anywhere.transcript.transcription.RecordUiState,
    again: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 40.dp, bottom = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // status line above the button
        Box(Modifier.height(64.dp), contentAlignment = Alignment.Center) {
            when {
                rec.recording -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val pulse = androidx.compose.animation.core.rememberInfiniteTransition(label = "rec")
                        val alpha by pulse.animateFloat(
                            initialValue = 1f,
                            targetValue = 0.25f,
                            animationSpec = androidx.compose.animation.core.infiniteRepeatable(
                                androidx.compose.animation.core.tween(700),
                                androidx.compose.animation.core.RepeatMode.Reverse,
                            ),
                            label = "recAlpha",
                        )
                        Box(
                            Modifier
                                .size(10.dp)
                                .alpha(alpha)
                                .background(MaterialTheme.colorScheme.error, CircleShape),
                        )
                        Text("Recording", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.error)
                    }
                    Text(Format.duration(rec.elapsedMs), style = MaterialTheme.typography.displayMediumEmphasized)
                }
                rec.preloading -> Text(
                    "Getting the model ready…",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                else -> Text(
                    if (again) "Record another take" else "Tap to start recording",
                    style = MaterialTheme.typography.titleLargeEmphasized,
                )
            }
        }

        // M3 Expressive shape-library button: a cookie that slowly spins while
        // recording. Only the container rotates; the icon stays upright.
        val spin = androidx.compose.animation.core.rememberInfiniteTransition(label = "spin")
        val angle by spin.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = androidx.compose.animation.core.infiniteRepeatable(
                androidx.compose.animation.core.tween(12_000, easing = androidx.compose.animation.core.LinearEasing),
            ),
            label = "angle",
        )
        val shape = if (rec.recording) MaterialShapes.Cookie12Sided.toShape() else MaterialShapes.Cookie9Sided.toShape()
        val container by androidx.compose.animation.animateColorAsState(
            when {
                rec.recording -> MaterialTheme.colorScheme.error
                rec.preloading -> MaterialTheme.colorScheme.surfaceContainerHighest
                else -> MaterialTheme.colorScheme.primary
            },
            label = "container",
        )
        val size by androidx.compose.animation.core.animateDpAsState(if (rec.recording) 152.dp else 136.dp, label = "size")
        Box(
            Modifier
                .size(size)
                .clickable(
                    enabled = !rec.preloading,
                    role = Role.Button,
                    onClickLabel = if (rec.recording) "Stop and transcribe" else "Start recording",
                    onClick = if (rec.recording) onStop else onStart,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .matchParentSize()
                    .graphicsLayer { rotationZ = if (rec.recording) angle else 0f }
                    .clip(shape)
                    .background(container),
            )
            if (rec.preloading) {
                LoadingIndicator(Modifier.size(72.dp))
            } else {
                Icon(
                    painterResource(if (rec.recording) R.drawable.ic_stop else R.drawable.ic_mic),
                    contentDescription = if (rec.recording) "Stop and transcribe" else "Start recording",
                    tint = if (rec.recording) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(48.dp),
                )
            }
        }

        Text(
            when {
                rec.recording && rec.liveText.isBlank() -> "Listening. Text shows up every few seconds."
                rec.recording -> "Tap stop to finish and polish the transcript."
                rec.preloading -> "Loading it first, so live text keeps up from the first word."
                else -> "Text appears live while you talk. When you stop, the whole take is transcribed again and saved to History."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 24.dp),
        )
    }
}

@Composable
private fun ErrorCard(
    message: String,
    modelMissing: Boolean,
    onGoToModels: () -> Unit,
    title: String = if (modelMissing) "A model is needed first" else "Recording failed",
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onErrorContainer)
            Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer)
            if (modelMissing) {
                Button(onClick = onGoToModels, shapes = ButtonDefaults.shapes()) { Text("Open Models") }
            }
        }
    }
}

@Composable
private fun MicDeniedCard() {
    val ctx = LocalContext.current
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "Microphone access needed",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Text(
                "Recording needs the microphone. Audio never leaves this device. " +
                    "If Android stopped asking, allow it in the app's settings.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            TextButton(shapes = ButtonDefaults.shapes(), onClick = {
                ctx.startActivity(
                    android.content.Intent(
                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.fromParts("package", ctx.packageName, null),
                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }) { Text("Open app settings") }
        }
    }
}
