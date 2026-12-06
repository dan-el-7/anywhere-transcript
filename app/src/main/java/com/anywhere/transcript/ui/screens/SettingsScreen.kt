package com.anywhere.transcript.ui.screens

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anywhere.transcript.R
import com.anywhere.transcript.data.DeviceTier
import com.anywhere.transcript.data.Hexagon
import com.anywhere.transcript.ui.AppViewModel

private val WHISPER_LANGUAGES = listOf("auto" to "Auto-detect") + listOf(
    "af" to "Afrikaans", "ar" to "Arabic", "hy" to "Armenian", "az" to "Azerbaijani", "be" to "Belarusian",
    "bn" to "Bengali", "bs" to "Bosnian", "bg" to "Bulgarian", "yue" to "Cantonese", "ca" to "Catalan",
    "zh" to "Chinese", "hr" to "Croatian", "cs" to "Czech", "da" to "Danish", "nl" to "Dutch",
    "en" to "English", "et" to "Estonian", "fi" to "Finnish", "fr" to "French", "gl" to "Galician",
    "de" to "German", "el" to "Greek", "gu" to "Gujarati", "he" to "Hebrew", "hi" to "Hindi",
    "hu" to "Hungarian", "is" to "Icelandic", "id" to "Indonesian", "it" to "Italian", "ja" to "Japanese",
    "kn" to "Kannada", "kk" to "Kazakh", "ko" to "Korean", "lv" to "Latvian", "lt" to "Lithuanian",
    "mk" to "Macedonian", "ms" to "Malay", "ml" to "Malayalam", "mr" to "Marathi", "ne" to "Nepali",
    "nb" to "Norwegian", "fa" to "Persian", "pl" to "Polish", "pt" to "Portuguese", "pa" to "Punjabi",
    "ro" to "Romanian", "ru" to "Russian", "sr" to "Serbian", "sk" to "Slovak", "sl" to "Slovenian",
    "es" to "Spanish", "sw" to "Swahili", "sv" to "Swedish", "tl" to "Tagalog", "ta" to "Tamil",
    "te" to "Telugu", "th" to "Thai", "tr" to "Turkish", "uk" to "Ukrainian", "ur" to "Urdu",
    "vi" to "Vietnamese", "cy" to "Welsh",
)

/** Builds one segmented list group: each item gets its position-aware shape. */
private class SegGroupScope {
    val items = mutableListOf<@Composable (ListItemShapes) -> Unit>()
    fun item(content: @Composable (ListItemShapes) -> Unit) { items += content }
}

@Composable
fun SettingsScreen(vm: AppViewModel, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val modelStates by vm.modelStates.collectAsStateWithLifecycle()
    val translatorReady = com.anywhere.transcript.data.ModelCatalog.translatorFor(Hexagon.deviceArch())
        ?.let { modelStates[it.id]?.status == com.anywhere.transcript.data.ModelStatus.DOWNLOADED } == true
    var showBackendWarning by remember { mutableStateOf(false) }
    val npuPresent = remember { Hexagon.deviceArch() != null }
    val folderPicker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree(),
    ) { tree -> if (tree != null) vm.setAutoExportFolder(tree) }
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        modifier = modifier.nestedScroll(scroll.nestedScrollConnection),
        // M3 Expressive: segmented list items (surface) sit on a surfaceContainer page
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        // draw under the gesture bar too; the scroll end pads by LocalPillPadding
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
        topBar = {
            com.anywhere.transcript.ui.components.ExpressiveTopBar(
                title = "Settings",
                scrollBehavior = scroll,
                navigationIcon = {
                    IconButton(onClick = onBack, shapes = IconButtonDefaults.shapes()) {
                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "Back")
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
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Section("Transcription") {
                item { shapes ->
                    var expanded by remember { mutableStateOf(false) }
                    val current = WHISPER_LANGUAGES.firstOrNull { it.first == settings.language }
                        ?: WHISPER_LANGUAGES.first()
                    Box {
                        SettingRow(shapes, "Language", "Spoken language of your audio", onClick = { expanded = true }) {
                            Text(current.second, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        }
                        androidx.compose.material3.DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                            WHISPER_LANGUAGES.forEach { (code, name) ->
                                androidx.compose.material3.DropdownMenuItem(
                                    text = { Text(name) },
                                    onClick = {
                                        vm.setLanguage(code)
                                        expanded = false
                                    },
                                )
                            }
                        }
                    }
                }
                item { shapes ->
                    SettingRow(
                        shapes,
                        "Translate to English",
                        if (translatorReady) "On the NPU translator, works with every model"
                        else "Whisper models only · get the Translator in Models for Qwen too",
                        onClick = { vm.setTranslate(!settings.translateToEnglish) },
                    ) {
                        Switch(checked = settings.translateToEnglish, onCheckedChange = { vm.setTranslate(it) })
                    }
                }
            }

            Section(
                "Engine",
                footer = "If the chosen engine can't start, the app falls back to the CPU on its own.",
            ) {
                item { RadioRow(it, "Auto", "Picks the engine that fits the model", settings.backendPref == "auto") { vm.setBackendPref("auto") } }
                item {
                    RadioRow(it, "NPU", "Whisper Turbo on the Snapdragon NPU", settings.backendPref == "qnn") {
                        if (npuPresent) vm.setBackendPref("qnn") else showBackendWarning = true
                    }
                }
                item { RadioRow(it, "GPU", "OpenCL on Adreno, can be unstable", settings.backendPref == "gpu") { vm.setBackendPref("gpu") } }
                item { RadioRow(it, "CPU", "Slowest, but works on every phone", settings.backendPref == "cpu") { vm.setBackendPref("cpu") } }
            }

            val folder = com.anywhere.transcript.data.TranscriptExporter.folderLabel(settings.autoExportUri)
            Section("Auto-export") {
                item { shapes ->
                    SettingRow(
                        shapes,
                        "Save to a folder",
                        folder ?: "Every finished transcript lands in a folder you pick",
                        onClick = { folderPicker.launch(null) },
                    ) {
                        Switch(
                            checked = folder != null,
                            onCheckedChange = { on -> if (on) folderPicker.launch(null) else vm.setAutoExportFolder(null) },
                        )
                    }
                }
                if (folder != null) {
                    com.anywhere.transcript.transcription.ExportFormat.entries.forEach { f ->
                        item { RadioRow(it, f.label, null, settings.exportFormat == f.key) { vm.setExportFormat(f.key) } }
                    }
                }
            }

            Section("Appearance") {
                item { shapes ->
                    ChoiceRow(
                        shapes,
                        "Theme",
                        null,
                        options = listOf("system" to "System", "light" to "Light", "dark" to "Dark"),
                        selected = settings.themeMode,
                        onSelect = { vm.setThemeMode(it) },
                    )
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    item { shapes ->
                        SettingRow(
                            shapes,
                            "Dynamic color",
                            "Colors from your wallpaper",
                            onClick = { vm.setDynamicColor(!settings.dynamicColor) },
                        ) {
                            Switch(checked = settings.dynamicColor, onCheckedChange = { vm.setDynamicColor(it) })
                        }
                    }
                }
            }

            Section("Advanced") {
                item { shapes ->
                    ChoiceRow(
                        shapes,
                        "Phone class",
                        "Decides which models are suggested.",
                        options = listOf("auto" to "Auto", "LOW" to "4 GB", "MID" to "8 GB", "FLAGSHIP" to "16 GB"),
                        selected = settings.tierOverride,
                        onSelect = { vm.setTierOverride(it) },
                    )
                }
                item { shapes ->
                    SettingRow(
                        shapes,
                        "Hide other chips' NPU packages",
                        "They can't run on this phone",
                        onClick = { vm.setHideIncompatibleModels(!settings.hideIncompatibleModels) },
                    ) {
                        Switch(
                            checked = settings.hideIncompatibleModels,
                            onCheckedChange = { vm.setHideIncompatibleModels(it) },
                        )
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }

    // backend guard: don't let the user pick QNN on a device that can't run it
    if (showBackendWarning) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showBackendWarning = false },
            title = { Text("No Qualcomm NPU") },
            text = {
                Text(
                    "This device doesn't expose a Hexagon NPU, so the " +
                        "QNN backend can't run here. Transcription would fall back to CPU anyway — " +
                        "keep Auto or pick CPU/GPU.",
                )
            },
            confirmButton = {
                TextButton(onClick = { showBackendWarning = false }, shapes = ButtonDefaults.shapes()) { Text("OK") }
            },
        )
    }
}

/** Section label, then the items as one segmented list group (2dp gaps, rounded ends). */
@Composable
private fun Section(title: String, footer: String? = null, build: SegGroupScope.() -> Unit) {
    val items = SegGroupScope().apply(build).items
    Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
        com.anywhere.transcript.ui.components.SectionLabel(title, Modifier.padding(bottom = 6.dp))
        items.forEachIndexed { i, item -> item(ListItemDefaults.segmentedShapes(index = i, count = items.size)) }
        if (footer != null) {
            HelperText(footer, Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp))
        }
    }
}

/** Title + subtitle, a control on the right; the whole item is tappable. */
@Composable
private fun SettingRow(
    shapes: ListItemShapes,
    title: String,
    subtitle: String?,
    onClick: () -> Unit,
    trailing: @Composable () -> Unit,
) {
    SegmentedListItem(
        onClick = onClick,
        shapes = shapes,
        modifier = Modifier.fillMaxWidth(),
        supportingContent = subtitle?.let { { Text(it) } },
        trailingContent = trailing,
    ) {
        Text(title)
    }
}

@Composable
private fun RadioRow(shapes: ListItemShapes, label: String, subtitle: String?, selected: Boolean, onClick: () -> Unit) {
    SegmentedListItem(
        selected = selected,
        onClick = onClick,
        shapes = shapes,
        modifier = Modifier.fillMaxWidth(),
        leadingContent = { RadioButton(selected = selected, onClick = null) },
        supportingContent = subtitle?.let { { Text(it) } },
    ) {
        Text(label)
    }
}

/** A list item holding a connected button group (single choice). */
@Composable
private fun ChoiceRow(
    shapes: ListItemShapes,
    title: String,
    subtitle: String?,
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    SegmentedListItem(
        shapes = shapes,
        modifier = Modifier.fillMaxWidth(),
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (subtitle != null) Text(subtitle)
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                ) {
                    options.forEachIndexed { i, (key, label) ->
                        ToggleButton(
                            checked = selected == key,
                            onCheckedChange = { onSelect(key) },
                            modifier = Modifier
                                .weight(1f)
                                .semantics { role = Role.RadioButton },
                            shapes = when (i) {
                                0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                                options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                                else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                            },
                        ) {
                            Text(label, maxLines = 1)
                        }
                    }
                }
            }
        },
    ) {
        Text(title)
    }
}

@Composable
private fun HelperText(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = modifier)
}
