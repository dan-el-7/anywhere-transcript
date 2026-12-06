package com.anywhere.transcript.ui.screens

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.input.nestedscroll.nestedScroll
import com.anywhere.transcript.ui.components.segmented
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anywhere.transcript.R
import com.anywhere.transcript.data.DeviceTier
import com.anywhere.transcript.data.Hexagon
import com.anywhere.transcript.data.ModelCatalog
import com.anywhere.transcript.data.ModelDownloadState
import com.anywhere.transcript.data.ModelInfo
import com.anywhere.transcript.data.ModelStatus
import com.anywhere.transcript.ui.AppViewModel
import com.anywhere.transcript.ui.components.Format
import com.anywhere.transcript.ui.components.SectionLabel

/** What the screen needs to know about this phone's NPU when drawing a QNN row. */
private data class Chip(val arch: String?, val name: String?, val confirmed: Boolean)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelsScreen(vm: AppViewModel, modifier: Modifier = Modifier) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val tier by vm.effectiveTier.collectAsStateWithLifecycle()
    val states by vm.modelStates.collectAsStateWithLifecycle()
    val customModels by vm.customModels.collectAsStateWithLifecycle()
    val customError by vm.customModelError.collectAsStateWithLifecycle()
    val importing by vm.importing.collectAsStateWithLifecycle()
    // re-measure storage when the set of installed models changes (not on
    // every download-progress tick: it walks the model directories)
    val installedKey = states.filterValues { it.status == ModelStatus.DOWNLOADED }.keys
    val usage = remember(installedKey) { vm.diskUsageBytes() }
    // the model transcription will actually use (manual pick if installed,
    // else the tier pick, else any installed model) — highlight THAT one
    val effectiveId = remember(settings.modelId, tier, installedKey) { vm.selectedModel()?.id }
    var confirmDelete by remember { mutableStateOf<Pair<ModelInfo, () -> Unit>?>(null) }
    var urlInput by rememberSaveable { mutableStateOf("") }

    // chip check: which QNN context-binary package actually loads on this SoC
    val soc = remember { Hexagon.socModel() }
    val chip = remember(soc) {
        val arch = Hexagon.archForSoc(soc)
        Chip(
            arch = arch,
            name = Hexagon.chipName(soc) ?: ModelCatalog.qnnModels.firstOrNull { it.qnnArch == arch }?.socLabel,
            confirmed = Hexagon.isConfirmedSoc(soc),
        )
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importModel(uri)
    }
    var showAll by rememberSaveable { mutableStateOf(false) }
    var showAdd by rememberSaveable { mutableStateOf(false) }

    // QNN explicitly selected: only context-binary packages can run on the
    // QNN engine, so the page shows NPU options only.
    val qnnMode = settings.backendPref == "qnn"
    // "Hide incompatible models" (on by default): drop NPU packages built for
    // other Hexagon archs. Needs a known arch; an unknown chip proves nothing.
    val hideOthers = settings.hideIncompatibleModels && chip.arch != null
    val catalog = ModelCatalog.all.filter { m ->
        (!qnnMode || m.qnnArch != null) && (m.qnnArch == null || !hideOthers || m.qnnArch == chip.arch)
    }
    fun statusOf(m: ModelInfo) = states[m.id]?.status ?: ModelStatus.NOT_DOWNLOADED
    val installed = (catalog + if (qnnMode) emptyList() else customModels).filter { statusOf(it) == ModelStatus.DOWNLOADED }
    val installedIds = installed.map { it.id }.toSet()

    // ---- curated picks for this phone: Qwen (most accurate), Whisper Turbo (fastest), the CPU tier pick ----
    val npuArch = chip.arch?.takeIf { chip.confirmed }
    val picks: List<ModelInfo> = buildList {
        npuArch?.let { a -> ModelCatalog.byId["qwen3asr-$a"]?.let(::add); ModelCatalog.byId["qnn-turbo-$a"]?.let(::add) }
        if (!qnnMode) add(ModelCatalog.recommendedFor(tier))
    }
    val recommended = picks.firstOrNull() ?: ModelCatalog.recommendedFor(tier)
    val suggested = picks.filter { it.id !in installedIds }

    @Composable
    fun ModelItem(model: ModelInfo, shapes: ListItemShapes, custom: Boolean = false, blurb: Boolean = false) = ModelListRow(
        model = model,
        shapes = shapes,
        state = states[model.id],
        inUse = effectiveId == model.id,
        recommended = model.id == recommended.id,
        chip = chip,
        blurb = if (blurb) blurbFor(model, chip) else null,
        onDownload = { vm.download(model) },
        onCancel = { vm.cancelDownload(model.id) },
        onDelete = {
            confirmDelete = model to {
                if (custom) vm.removeCustomModel(model.id) else vm.deleteModel(model.id)
            }
        },
        onSelect = { vm.selectModel(model.id) },
    )

    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = modifier.nestedScroll(scroll.nestedScrollConnection),
        // M3 Expressive: segmented list items (surface) sit on a surfaceContainer page
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        // draw under the gesture bar too; the scroll end pads by LocalPillPadding
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
        topBar = {
            com.anywhere.transcript.ui.components.ExpressiveTopBar(
                title = "Models",
                subtitle = listOfNotNull(chip.name ?: soc, Format.bytes(usage) + " used").joinToString(" · "),
                scrollBehavior = scroll,
            )
        },
    ) { pad ->
        // re-check disk state on entry (files can appear via adb push or imports)
        LaunchedEffect(Unit) { vm.rescanModels() }
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // ---- hero: what runs now, or the one thing to get -------------------------
            item(key = "hero") {
                val current = installed.firstOrNull { it.id == effectiveId }
                if (current != null) {
                    InUseCard(
                        model = current,
                        where = whereItRuns(current, chip),
                        auto = settings.modelId == null,
                        onAutoChange = { auto -> vm.selectModel(if (auto) null else effectiveId) },
                    )
                } else {
                    RecommendedCard(recommended, chip, state = states[recommended.id], onDownload = { vm.download(recommended) }, onCancel = { vm.cancelDownload(recommended.id) })
                }
            }

            // ---- installed (other than the one in use) ---------------------------------
            val others = installed.filter { it.id != effectiveId }
            if (others.isNotEmpty()) item(key = "installed") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Downloaded")
                    Group {
                        others.forEachIndexed { i, m -> ModelItem(m, segmented(i, others.size), custom = customModels.any { it.id == m.id }) }
                    }
                }
            }

            // ---- suggestions for this phone ---------------------------------------------
            val toSuggest = suggested.filter { installed.isNotEmpty() || it.id != recommended.id }
            if (toSuggest.isNotEmpty()) item(key = "suggested") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("For your phone")
                    Group {
                        toSuggest.forEachIndexed { i, m -> ModelItem(m, segmented(i, toSuggest.size), blurb = true) }
                    }
                }
            }

            // ---- translator: an add-on for "Translate to English", never a speech model --------
            ModelCatalog.translatorFor(chip.arch)?.let { t ->
                item(key = "translator") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SectionLabel("Translation")
                        Group {
                            ModelListRow(
                                model = t,
                                shapes = segmented(0, 1),
                                state = states[t.id],
                                inUse = false,
                                recommended = false,
                                chip = chip,
                                blurb = "any language to English · NPU",
                                onDownload = { vm.download(t) },
                                onCancel = { vm.cancelDownload(t.id) },
                                onDelete = { confirmDelete = t to { vm.deleteModel(t.id) } },
                                onSelect = {},
                            )
                        }
                    }
                }
            }

            // ---- everything else, behind one row ----------------------------------------
            item(key = "browse") {
                Group {
                    SegmentedListItem(
                        onClick = { showAll = !showAll },
                        shapes = segmented(0, 2),
                        modifier = Modifier.fillMaxWidth(),
                        leadingContent = { Icon(painterResource(R.drawable.ic_list), contentDescription = null) },
                        supportingContent = { Text("All sizes and chips", maxLines = 1) },
                        trailingContent = {
                            Icon(
                                painterResource(R.drawable.ic_chevron_right),
                                contentDescription = null,
                                modifier = Modifier.graphicsLayer { rotationZ = if (showAll) 90f else 0f },
                            )
                        },
                    ) { Text("Browse all models") }
                    SegmentedListItem(
                        onClick = { showAdd = true },
                        shapes = segmented(1, 2),
                        modifier = Modifier.fillMaxWidth(),
                        leadingContent = { Icon(painterResource(R.drawable.ic_download), contentDescription = null) },
                        supportingContent = { Text("ggml .bin or NPU .zip", maxLines = 1) },
                    ) { Text("Add from a link or file") }
                }
            }
            if (showAll) {
                val shown = installedIds + suggested.map { it.id }
                val groups: List<Pair<String, List<ModelInfo>>> = buildList {
                    val npu = catalog.filter { it.qnnArch != null && it.id !in shown }
                    if (npu.isNotEmpty()) add("NPU" to npu)
                    if (!qnnMode) DeviceTier.entries.reversed().forEach { group ->
                        val models = catalog
                            .filter { it.qnnArch == null && it.tier == group && it.id !in shown }
                            .sortedBy { it.sizeBytes }
                        val name = group.label.substringBefore(" ·") + if (group == tier) " · your phone" else ""
                        if (models.isNotEmpty()) add(name to models)
                    }
                    val pendingCustom = customModels.filter { it.id !in shown }
                    if (pendingCustom.isNotEmpty()) add("Your links" to pendingCustom)
                }
                groups.forEach { (name, models) ->
                    item(key = "group-$name") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SectionLabel(name)
                            Group {
                                models.forEachIndexed { i, m ->
                                    ModelItem(m, segmented(i, models.size), custom = customModels.any { it.id == m.id })
                                }
                            }
                        }
                    }
                }
            }

            item(key = "footer") { Spacer(Modifier.height(24.dp + com.anywhere.transcript.ui.components.LocalPillPadding.current)) }
        }
    }

    if (showAdd || importing || customError != null) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { if (!importing) { showAdd = false; vm.clearCustomModelError() } },
            title = { Text("Add a model") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        "Paste a link to a ggml Whisper model, or import a .bin or NPU .zip from your files.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        isError = customError != null && urlInput.isNotBlank(),
                        placeholder = { Text("https://huggingface.co/…/ggml-model.bin") },
                    )
                    if (importing) {
                        LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                        Text(
                            "Copying the model into the app. Large files take a minute.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    customError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                TextButton(
                    shapes = ButtonDefaults.shapes(),
                    enabled = urlInput.isNotBlank() && !importing,
                    // close only once the URL was accepted
                    onClick = { vm.addCustomModel(urlInput) { urlInput = ""; showAdd = false } },
                ) { Text("Add link") }
            },
            dismissButton = {
                TextButton(
                    shapes = ButtonDefaults.shapes(),
                    enabled = !importing,
                    onClick = { importLauncher.launch(arrayOf("*/*")) },
                ) { Text(if (importing) "Importing…" else "Import file") }
            },
        )
    }

    confirmDelete?.let { (model, action) ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete ${model.label}?") },
            text = {
                Text(
                    "The model file is removed from this phone" +
                        (if (model.sizeBytes > 0) " (${Format.bytes(model.sizeBytes)})" else "") +
                        ". You can download it again later.",
                )
            },
            confirmButton = {
                TextButton(shapes = ButtonDefaults.shapes(), onClick = {
                    action()
                    confirmDelete = null
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = null }, shapes = ButtonDefaults.shapes()) { Text("Cancel") }
            },
        )
    }
}

/** A segmented list group: items 2dp apart, the group's outer corners rounded. */
@Composable
private fun Group(content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) { content() }
}

/** One plain line on why you'd pick this model. */
private fun blurbFor(m: ModelInfo, chip: Chip): String = when {
    ModelCatalog.isQwenPackage(m.id) -> "Most accurate · runs on the NPU · 30 languages"
    ModelCatalog.isWhisperQnnPackage(m.id) -> "Fastest · runs on the NPU · 99 languages"
    m.tier == DeviceTier.LOW -> "Small and quick · works on any phone"
    m.tier == DeviceTier.MID -> "Balanced · works on any phone"
    else -> "Accurate but slower · runs on the CPU"
}

private fun whereItRuns(m: ModelInfo, chip: Chip): String =
    if (m.qnnArch != null) "On the NPU · ${chip.name ?: m.socLabel ?: "Snapdragon"}" else "On the CPU"

@Composable
private fun InUseCard(model: ModelInfo, where: String, auto: Boolean, onAutoChange: (Boolean) -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
    ) {
        Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("In use", style = MaterialTheme.typography.labelLarge)
            Text(model.label, style = MaterialTheme.typography.headlineSmallEmphasized)
            Text(where + (if (model.sizeBytes > 0) " · ${Format.bytes(model.sizeBytes)}" else ""), style = MaterialTheme.typography.bodyMedium)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp)
                    .clickable { onAutoChange(!auto) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Pick the best one automatically", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Switch(checked = auto, onCheckedChange = onAutoChange)
            }
        }
    }
}

@Composable
private fun RecommendedCard(model: ModelInfo, chip: Chip, state: ModelDownloadState?, onDownload: () -> Unit, onCancel: () -> Unit) {
    val status = state?.status ?: ModelStatus.NOT_DOWNLOADED
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Recommended for your phone", style = MaterialTheme.typography.labelLarge)
            Text(model.label, style = MaterialTheme.typography.headlineSmallEmphasized)
            Text(blurbFor(model, chip), style = MaterialTheme.typography.bodyMedium)
            if (status == ModelStatus.FAILED && state?.error != null) {
                Text("Last try failed: ${state.error}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.height(6.dp))
            if (status == ModelStatus.DOWNLOADING) {
                val total = state?.totalBytes ?: 0L
                if (total > 0) {
                    LinearWavyProgressIndicator(progress = { (state!!.downloadedBytes.toFloat() / total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    Text("${Format.bytes(state!!.downloadedBytes)} of ${Format.bytes(total)}", style = MaterialTheme.typography.bodySmall)
                } else {
                    LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                }
                TextButton(onClick = onCancel, shapes = ButtonDefaults.shapes()) { Text("Cancel") }
            } else {
                val h = ButtonDefaults.MediumContainerHeight
                Button(
                    onClick = onDownload,
                    shapes = ButtonDefaults.shapesFor(h),
                    contentPadding = ButtonDefaults.contentPaddingFor(h, hasStartIcon = true),
                    modifier = Modifier.heightIn(min = h),
                ) {
                    Icon(painterResource(R.drawable.ic_download), contentDescription = null, modifier = Modifier.size(ButtonDefaults.iconSizeFor(h)))
                    Spacer(Modifier.width(ButtonDefaults.iconSpacingFor(h)))
                    Text(
                        (if (status == ModelStatus.FAILED) "Retry" else "Download") +
                            " · ${Format.bytes(model.sizeBytes)}",
                    )
                }
            }
        }
    }
}

@Composable
private fun ModelListRow(
    model: ModelInfo,
    shapes: ListItemShapes,
    state: ModelDownloadState?,
    inUse: Boolean,
    recommended: Boolean,
    chip: Chip,
    blurb: String? = null,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
    onSelect: () -> Unit,
) {
    val status = state?.status ?: ModelStatus.NOT_DOWNLOADED
    val installed = status == ModelStatus.DOWNLOADED
    val wrongChip = model.qnnArch != null && chip.arch != null && model.qnnArch != chip.arch

    // one short line: size, language, and only the facts that matter
    val details = buildList {
        if (status == ModelStatus.DOWNLOADING && state != null && state.totalBytes > 0) {
            add("${Format.bytes(state.downloadedBytes)} of ${Format.bytes(state.totalBytes)}")
        } else if (model.sizeBytes > 0) {
            add(Format.bytes(model.sizeBytes))
        }
        when {
            blurb != null -> add(blurb)
            model.qnnArch != null && model.qnnArch == chip.arch -> add("NPU")
            model.qnnArch != null -> add("for ${model.socLabel}")
            !model.multilingual -> add("English only")
            model.note != null -> add(model.note.lowercase())
        }
    }.joinToString(" · ")

    val note = when {
        status == ModelStatus.FAILED && state?.error != null -> "Download failed: ${state.error}" to MaterialTheme.colorScheme.error
        wrongChip -> "Won't run on this phone's NPU." to MaterialTheme.colorScheme.error
        model.qnnArch != null && model.qnnArch == chip.arch && !chip.confirmed ->
            "Same NPU generation as ${model.socLabel}, not confirmed on ${chip.name ?: "your chip"} yet. A CPU model always works." to
                MaterialTheme.colorScheme.tertiary
        else -> null
    }

    SegmentedListItem(
        selected = inUse,
        onClick = { if (installed) onSelect() else if (status == ModelStatus.NOT_DOWNLOADED || status == ModelStatus.FAILED) onDownload() },
        shapes = shapes,
        enabled = installed || status == ModelStatus.NOT_DOWNLOADED || status == ModelStatus.FAILED,
        modifier = Modifier.fillMaxWidth(),
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(details)
                if (status == ModelStatus.DOWNLOADING) {
                    val total = state?.totalBytes ?: 0L
                    if (total > 0) {
                        LinearWavyProgressIndicator(
                            progress = { (state!!.downloadedBytes.toFloat() / total).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
                note?.let { (text, color) -> Text(text, color = color) }
            }
        },
        trailingContent = {
            when (status) {
                ModelStatus.DOWNLOADED -> IconButton(onClick = onDelete, shapes = IconButtonDefaults.shapes()) {
                    Icon(painterResource(R.drawable.ic_delete), contentDescription = "Delete ${model.label}")
                }
                ModelStatus.DOWNLOADING -> IconButton(onClick = onCancel, shapes = IconButtonDefaults.shapes()) {
                    Icon(painterResource(R.drawable.ic_close), contentDescription = "Cancel download")
                }
                else -> IconButton(onClick = onDownload, shapes = IconButtonDefaults.shapes()) {
                    Icon(
                        painterResource(R.drawable.ic_download),
                        contentDescription = if (status == ModelStatus.FAILED) "Retry download" else "Download ${model.label}",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                model.label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            when {
                inUse -> Tag("In use")
                recommended -> Tag("Best pick")
            }
        }
    }
}

@Composable
private fun Tag(text: String) {
    Surface(
        color = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
        shape = androidx.compose.foundation.shape.CircleShape,
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
    }
}
