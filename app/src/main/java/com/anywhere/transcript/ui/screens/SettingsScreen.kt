package com.anywhere.transcript.ui.screens

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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

private val WHISPER_LANGUAGES = listOf(
    "auto" to "Auto-detect",
    "en" to "English", "de" to "German", "fr" to "French", "es" to "Spanish", "it" to "Italian",
    "pt" to "Portuguese", "nl" to "Dutch", "ru" to "Russian", "uk" to "Ukrainian", "pl" to "Polish",
    "tr" to "Turkish", "ar" to "Arabic", "zh" to "Chinese", "ja" to "Japanese", "ko" to "Korean",
    "hi" to "Hindi", "id" to "Indonesian", "vi" to "Vietnamese", "th" to "Thai", "fa" to "Persian",
    "he" to "Hebrew", "el" to "Greek", "sv" to "Swedish", "da" to "Danish", "nb" to "Norwegian",
    "fi" to "Finnish", "cs" to "Czech", "hu" to "Hungarian", "ro" to "Romanian", "bg" to "Bulgarian",
    "hr" to "Croatian", "sk" to "Slovak", "ca" to "Catalan",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(vm: AppViewModel, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    var showBackendWarning by remember { mutableStateOf(false) }
    val folderPicker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree(),
    ) { tree -> if (tree != null) vm.setAutoExportFolder(tree) }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_close), contentDescription = "Back")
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
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SectionCard("Transcription") {
                var expanded by remember { mutableStateOf(false) }
                val current = WHISPER_LANGUAGES.firstOrNull { it.first == settings.language }
                    ?: WHISPER_LANGUAGES.first()
                Box {
                    SettingRow("Language", "Spoken language of your audio", onClick = { expanded = true }) {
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
                SettingRow(
                    "Translate to English",
                    "Needs a multilingual model",
                    onClick = { vm.setTranslate(!settings.translateToEnglish) },
                ) {
                    Switch(checked = settings.translateToEnglish, onCheckedChange = { vm.setTranslate(it) })
                }
            }

            SectionCard("Engine") {
                val npuPresent = remember { Hexagon.deviceArch() != null }
                RadioRow("Auto", "Picks the engine that fits the model", settings.backendPref == "auto") { vm.setBackendPref("auto") }
                RadioRow("NPU", "Whisper Turbo on the Snapdragon NPU. Fastest.", settings.backendPref == "qnn") {
                    if (npuPresent) vm.setBackendPref("qnn") else showBackendWarning = true
                }
                RadioRow("GPU", "OpenCL on Adreno. Some phones don't like it.", settings.backendPref == "gpu") { vm.setBackendPref("gpu") }
                RadioRow("CPU", "Slowest, but works on every phone", settings.backendPref == "cpu") { vm.setBackendPref("cpu") }
                HelperText(
                    "If the chosen engine can't start, the app falls back to the CPU on its own.",
                    Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }

            SectionCard("Auto-export") {
                val folder = com.anywhere.transcript.data.TranscriptExporter.folderLabel(settings.autoExportUri)
                SettingRow(
                    "Save to a folder",
                    folder ?: "Every finished transcript lands in a folder you pick",
                    onClick = { folderPicker.launch(null) },
                ) {
                    Switch(
                        checked = folder != null,
                        onCheckedChange = { on -> if (on) folderPicker.launch(null) else vm.setAutoExportFolder(null) },
                    )
                }
                if (folder != null) {
                    com.anywhere.transcript.transcription.ExportFormat.entries.forEach { f ->
                        RadioRow(f.label, null, settings.exportFormat == f.key) { vm.setExportFormat(f.key) }
                    }
                }
            }

            SectionCard("Appearance") {
                Segmented(
                    options = listOf("system" to "System", "light" to "Light", "dark" to "Dark"),
                    selected = settings.themeMode,
                    onSelect = { vm.setThemeMode(it) },
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    SettingRow(
                        "Dynamic color",
                        "Colors from your wallpaper",
                        onClick = { vm.setDynamicColor(!settings.dynamicColor) },
                    ) {
                        Switch(checked = settings.dynamicColor, onCheckedChange = { vm.setDynamicColor(it) })
                    }
                }
            }

            SectionCard("Advanced") {
                Text(
                    "Phone class",
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
                )
                HelperText(
                    "Decides which models are suggested and how much audio is processed at once.",
                    Modifier.padding(horizontal = 16.dp),
                )
                Segmented(
                    options = listOf("auto" to "Auto", "LOW" to "4 GB", "MID" to "8 GB", "FLAGSHIP" to "16 GB"),
                    selected = settings.tierOverride,
                    onSelect = { vm.setTierOverride(it) },
                )
                SettingRow(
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

            androidx.compose.foundation.layout.Spacer(Modifier.padding(bottom = 16.dp))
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
                TextButton(onClick = { showBackendWarning = false }) { Text("OK") }
            },
        )
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        com.anywhere.transcript.ui.components.SectionLabel(title)
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = androidx.compose.material3.CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
            ),
        ) {
            Column(Modifier.padding(vertical = 8.dp)) { content() }
        }
    }
}

/** Title + subtitle on the left, a control on the right; the whole row is tappable. */
@Composable
private fun SettingRow(title: String, subtitle: String?, onClick: () -> Unit, trailing: @Composable () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) HelperText(subtitle)
        }
        trailing()
    }
}

@Composable
private fun RadioRow(label: String, subtitle: String?, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.padding(start = 16.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) HelperText(subtitle)
        }
    }
}

@Composable
private fun Segmented(options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    androidx.compose.material3.SingleChoiceSegmentedButtonRow(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        options.forEachIndexed { i, (key, label) ->
            SegmentedButton(
                selected = selected == key,
                onClick = { onSelect(key) },
                shape = androidx.compose.material3.SegmentedButtonDefaults.itemShape(i, options.size),
                label = { Text(label, maxLines = 1) },
            )
        }
    }
}

@Composable
private fun HelperText(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = modifier)
}
