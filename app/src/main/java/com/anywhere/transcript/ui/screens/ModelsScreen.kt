package com.anywhere.transcript.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anywhere.transcript.R
import com.anywhere.transcript.data.DeviceTier
import com.anywhere.transcript.data.Hexagon
import com.anywhere.transcript.data.ModelCatalog
import com.anywhere.transcript.data.ModelInfo
import com.anywhere.transcript.data.ModelStatus
import com.anywhere.transcript.ui.AppViewModel
import com.anywhere.transcript.ui.components.Format

private fun backendLabel(name: String, kind: String): String = when {
    // HTP/accel never reach here (filtered out of the capability row above —
    // raw DSP dispatch is a dead end); only CPU/GPU labels remain.
    kind == "gpu" -> "$name GPU"
    else -> name
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ModelsScreen(vm: AppViewModel, modifier: Modifier = Modifier) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val tier by vm.effectiveTier.collectAsStateWithLifecycle()
    val states by vm.modelStates.collectAsStateWithLifecycle()
    val customModels by vm.customModels.collectAsStateWithLifecycle()
    val customError by vm.customModelError.collectAsStateWithLifecycle()
    val backends = remember { vm.backends }
    val importing by vm.importing.collectAsStateWithLifecycle()
    // re-measure storage when the set of installed models changes (not on
    // every download-progress tick: it walks the model directories)
    val installedKey = states.filterValues { it.status == ModelStatus.DOWNLOADED }.keys
    val usage = remember(installedKey) { vm.diskUsageBytes() }
    // the model transcription will actually use (manual pick if installed,
    // else the tier pick, else any installed model) — highlight THAT one
    val effectiveId = remember(settings.modelId, tier, installedKey) { vm.selectedModel()?.id }
    var confirmDelete by remember { mutableStateOf<Pair<ModelInfo, () -> Unit>?>(null) }
    fun askDelete(model: ModelInfo, action: () -> Unit) {
        confirmDelete = model to action
    }

    var urlInput by rememberSaveable { mutableStateOf("") }

    // chip check: which QNN context-binary package actually loads on this SoC
    val soc = remember { Hexagon.socModel() }
    val myArch = remember(soc) { Hexagon.archForSoc(soc) }
    val myArchLabel = remember(soc, myArch) {
        Hexagon.chipName(soc) ?: ModelCatalog.qnnModels.firstOrNull { it.qnnArch == myArch }?.socLabel
    }
    val chipConfirmed = remember(soc) { Hexagon.isConfirmedSoc(soc) }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) vm.importModel(uri)
    }

    Scaffold(
        modifier = modifier,
        topBar = { TopAppBar(title = { Text("Models") }) },
    ) { pad ->
        // re-check disk state on entry (files can appear via adb push or imports)
        LaunchedEffect(Unit) { vm.rescanModels() }
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // ---- device info --------------------------------------------------------
            item(key = "device") {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("This device", style = MaterialTheme.typography.titleMedium)
                        // Capability row: only engines that actually work from an app.
                        // Raw HTP is deliberately NOT listed: per Qualcomm, the HTP
                        // backend runs quantized/precompiled graphs only (never a raw
                        // float model), and app-UID DSP sessions are OEM-gated —
                        // detection APIs report HTP even where app sessions are
                        // blocked. The NPU story here is the QNN chip below.
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            AssistChip(onClick = {}, label = { Text(tier.label) })
                            if (backends.isEmpty()) {
                                AssistChip(onClick = {}, label = { Text("CPU") })
                            } else {
                                backends
                                    .filter { b ->
                                        !b.name.startsWith("HTP") &&
                                            !b.name.contains("Hexagon", true) &&
                                            b.kind != "accel"
                                    }
                                    .forEach { b ->
                                        AssistChip(onClick = {}, label = { Text(backendLabel(b.name, b.kind)) })
                                    }
                            }
                            if (myArch != null) {
                                AssistChip(onClick = {}, label = { Text("QNN · NPU") })
                            }
                        }
                        if (soc != null) {
                            Text(
                                if (myArch != null) "Chip: $soc · Hexagon $myArch NPU"
                                else "Chip: $soc",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            "Models use ${Format.bytes(usage)} of storage",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            remember { vm.engineInfo },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 4,
                        )
                    }
                }
            }

            // ---- recommended for this device ----------------------------------------
            // QNN explicitly selected: only context-binary packages can run on the
            // QNN engine, so the page shows QNN options only.
            val qnnMode = settings.backendPref == "qnn"
            // "Hide incompatible models" (on by default): drop QNN packages built
            // for other Hexagon archs — they can never load here. Needs a known
            // arch; when the chip is unrecognized nothing is proven incompatible.
            val hideOthers = settings.hideIncompatibleModels && myArch != null
            val visibleQnn = if (hideOthers) {
                ModelCatalog.qnnModels.filter { it.qnnArch == myArch }
            } else {
                ModelCatalog.qnnModels
            }
            val recommended = if (qnnMode) {
                ModelCatalog.byId["qnn-turbo-$myArch"] ?: ModelCatalog.qnnModels.first()
            } else {
                ModelCatalog.recommendedFor(tier)
            }
            item(key = "recommended") {
                SectionHeader(if (qnnMode) "For your NPU" else "For your device", tag = null)
                RecommendedCard(
                    model = recommended,
                    state = states[recommended.id],
                    selected = if (qnnMode) (settings.modelId ?: recommended.id) == recommended.id else effectiveId == recommended.id,
                    onDownload = { vm.download(recommended) },
                    onCancelDownload = { vm.cancelDownload(recommended.id) },
                    onDelete = { askDelete(recommended) { vm.deleteModel(recommended.id) } },
                    onSelect = { vm.selectModel(recommended.id) },
                )
            }

            if (qnnMode) {
                // ---- QNN packages only ------------------------------------------
                item(key = "hdr-qnn") {
                    SectionHeader("NPU packages (QNN)", tag = null)
                }
                items(visibleQnn, key = { it.id }) { model ->
                    ModelRow(
                        model = model,
                        state = states[model.id],
                        selected = (settings.modelId
                            ?: ModelCatalog.byId["qnn-turbo-$myArch"]?.id) == model.id,
                        myArch = myArch,
                        myArchLabel = myArchLabel,
                        chipConfirmed = chipConfirmed,
                        onDownload = { vm.download(model) },
                        onCancelDownload = { vm.cancelDownload(model.id) },
                        onDelete = { askDelete(model) { vm.deleteModel(model.id) } },
                        onSelect = { vm.selectModel(model.id) },
                    )
                }
            } else {
                // ---- all models, grouped by tier ------------------------------------
                item(key = "hdr-all") {
                    SectionHeader("All models", tag = null)
                }
                DeviceTier.entries.forEach { group ->
                    val models = ModelCatalog.forTier(group)
                        .filter { m -> !hideOthers || m.qnnArch == null || m.qnnArch == myArch }
                        .sortedBy { it.sizeBytes }
                    item(key = "sub-$group") {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                group.label.substringBefore("·").trim(),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (group == tier) {
                                AssistChip(onClick = {}, label = { Text("your tier") })
                            }
                        }
                    }
                    items(models, key = { it.id }) { model ->
                        ModelRow(
                            model = model,
                            state = states[model.id],
                            selected = effectiveId == model.id,
                            myArch = myArch,
                            myArchLabel = myArchLabel,
                            chipConfirmed = chipConfirmed,
                            onDownload = { vm.download(model) },
                            onCancelDownload = { vm.cancelDownload(model.id) },
                            onDelete = { askDelete(model) { vm.deleteModel(model.id) } },
                            onSelect = { vm.selectModel(model.id) },
                        )
                    }
                }
            }

            // ---- custom models --------------------------------------------------------
            item(key = "hdr-custom") {
                SectionHeader("Custom models", tag = null)
                Text(
                    "Add a ggml Whisper model from a URL, or import a .bin / QNN .zip package from this device.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            items(customModels, key = { it.id }) { model ->
                ModelRow(
                    model = model,
                    state = states[model.id],
                    selected = effectiveId == model.id,
                    onDownload = { vm.download(model) },
                    onCancelDownload = { vm.cancelDownload(model.id) },
                    onDelete = { askDelete(model) { vm.removeCustomModel(model.id) } },
                    onSelect = { vm.selectModel(model.id) },
                )
            }
            if (customModels.isEmpty()) {
                item(key = "custom-empty") {
                    Text(
                        "No custom models yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            item(key = "custom-add") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        isError = customError != null && urlInput.isNotBlank(),
                        placeholder = { Text("https://huggingface.co/…/ggml-model.bin") },
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(
                            onClick = {
                                // clear the field only once the URL was accepted
                                vm.addCustomModel(urlInput) { urlInput = "" }
                            },
                            enabled = urlInput.isNotBlank(),
                        ) {
                            Text("Add by URL")
                        }
                        Button(
                            onClick = { importLauncher.launch(arrayOf("*/*")) },
                            enabled = !importing,
                        ) {
                            Text(if (importing) "Importing…" else "Import file")
                        }
                    }
                    if (importing) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(
                            "Copying the model into the app — large files take a minute.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (customError != null) {
                        Text(
                            customError!!,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        TextButton(onClick = { vm.clearCustomModelError() }) { Text("Dismiss") }
                    }
                }
            }

            item(key = "auto") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = settings.modelId == null, onClick = { vm.selectModel(null) })
                    Spacer(Modifier.width(8.dp))
                    Text("Automatic — use the recommended model for this device")
                }
            }

            item(key = "footer") { Spacer(Modifier.height(32.dp)) }
        }
    }

    confirmDelete?.let { (model, action) ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete ${model.label}?") },
            text = {
                Text(
                    "The model file is removed from this device" +
                        (if (model.sizeBytes > 0) " (${Format.bytes(model.sizeBytes)})" else "") +
                        ". You can download it again later.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    action()
                    confirmDelete = null
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun SectionHeader(title: String, tag: String?) {
    Column {
        Text(title, style = MaterialTheme.typography.titleMedium)
        HorizontalDivider(
            modifier = Modifier.padding(top = 6.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
        )
    }
}

@Composable
private fun RecommendedCard(
    model: ModelInfo,
    state: com.anywhere.transcript.data.ModelDownloadState?,
    selected: Boolean,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onDelete: () -> Unit,
    onSelect: () -> Unit,
) {
    val status = state?.status ?: ModelStatus.NOT_DOWNLOADED
    Card(
        modifier = Modifier.fillMaxWidth(),
        border = if (selected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
        colors = if (selected) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
        else CardDefaults.cardColors(),
        onClick = { if (status == ModelStatus.DOWNLOADED) onSelect() },
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(model.label, style = MaterialTheme.typography.titleMedium)
                    Text(
                        "${Format.bytes(model.sizeBytes)} · ${model.params} params · " +
                            if (model.multilingual) "Multilingual" else "English",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                DownloadAction(status, state, onDownload, onCancelDownload, onDelete)
            }
            if (status == ModelStatus.DOWNLOADING && state != null && state.totalBytes > 0) {
                LinearProgressIndicator(
                    progress = { (state.downloadedBytes.toFloat() / state.totalBytes).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "${Format.bytes(state.downloadedBytes)} / ${Format.bytes(state.totalBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (status == ModelStatus.FAILED && state?.error != null) {
                Text(
                    "Download failed: ${state.error}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            when (status) {
                ModelStatus.DOWNLOADED ->
                    AssistChip(onClick = onSelect, label = { Text(if (selected) "✓ Selected" else "Use this") })
                ModelStatus.DOWNLOADING -> Unit
                else -> AssistChip(onClick = onDownload, label = { Text(if (status == ModelStatus.FAILED) "Retry download" else "Download") })
            }
        }
    }
}

@Composable
private fun ModelRow(
    model: ModelInfo,
    state: com.anywhere.transcript.data.ModelDownloadState?,
    selected: Boolean,
    myArch: String? = null,
    myArchLabel: String? = null,
    chipConfirmed: Boolean = true,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onDelete: () -> Unit,
    onSelect: () -> Unit,
) {
    val status = state?.status ?: ModelStatus.NOT_DOWNLOADED
    Card(
        modifier = Modifier.fillMaxWidth(),
        border = if (selected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
        colors = if (selected) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
        else CardDefaults.cardColors(),
        onClick = { if (status == ModelStatus.DOWNLOADED) onSelect() },
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(model.label, style = MaterialTheme.typography.titleSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            if (model.sizeBytes > 0) Format.bytes(model.sizeBytes) else "—",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(model.params + " params", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            if (model.multilingual) "Multilingual" else "English",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                DownloadAction(status, state, onDownload, onCancelDownload, onDelete)
            }
            if (status == ModelStatus.DOWNLOADING && state != null && state.totalBytes > 0) {
                LinearProgressIndicator(
                    progress = { (state.downloadedBytes.toFloat() / state.totalBytes).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "${Format.bytes(state.downloadedBytes)} / ${Format.bytes(state.totalBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (status == ModelStatus.FAILED && state?.error != null) {
                Text(
                    "Download failed: ${state.error}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (model.qnnArch != null) {
                // NPU packages are arch-locked: say plainly which chip each fits
                val chipText = when (myArch) {
                    model.qnnArch -> "✓ Your chip — ${myArchLabel ?: "Hexagon $myArch"}"
                    null -> "Hexagon ${model.qnnArch} · ${model.socLabel}"
                    else -> "For ${model.socLabel}"
                }
                AssistChip(onClick = {}, label = { Text(chipText) })
                if (model.qnnArch == myArch && !chipConfirmed) {
                    Text(
                        "Built for ${model.socLabel}, which has the same NPU generation. It should run on " +
                            "${myArchLabel ?: "your chip"}, but that hasn't been confirmed yet. If it fails to " +
                            "start, a CPU model still works.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
                if (myArch != null && model.qnnArch != myArch) {
                    Text(
                        "⚠ Built for a different Hexagon version — this package won't run on this device's NPU.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            } else if (model.note != null && status != ModelStatus.DOWNLOADING) {
                AssistChip(onClick = {}, label = { Text(model.note) })
            }
        }
    }
}

@Composable
private fun DownloadAction(
    status: ModelStatus,
    state: com.anywhere.transcript.data.ModelDownloadState?,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onDelete: () -> Unit = {},
) {
    when (status) {
        ModelStatus.DOWNLOADED -> IconButton(onClick = onDelete) {
            Icon(
                painter = painterResource(R.drawable.ic_delete),
                contentDescription = "Delete model",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        ModelStatus.DOWNLOADING -> IconButton(onClick = onCancelDownload) {
            Icon(painterResource(R.drawable.ic_close), contentDescription = "Cancel download")
        }
        ModelStatus.FAILED -> IconButton(onClick = onDownload) {
            Icon(painterResource(R.drawable.ic_download), contentDescription = "Retry download")
        }
        ModelStatus.NOT_DOWNLOADED -> FilledTonalIconButton(onClick = onDownload) {
            Icon(painterResource(R.drawable.ic_download), contentDescription = "Download")
        }
    }
}
