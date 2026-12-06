package com.anywhere.transcript.ui.components

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.anywhere.transcript.transcription.ExportFormat
import com.anywhere.transcript.transcription.TranscriptFormat
import com.anywhere.transcript.transcription.TranscriptSegment

/**
 * "Save as…" with a format menu (TXT, TXT with timestamps, SRT). Opens the
 * system Save dialog with the audio's name, then hands the chosen document
 * and the rendered content to [onSave].
 */
@Composable
fun SaveAsButton(
    fileName: String,
    text: String,
    segments: List<TranscriptSegment>,
    audioDurationMs: Long,
    onSave: (Uri, String) -> Unit,
    modifier: Modifier = Modifier,
    outlined: Boolean = true,
) {
    var menu by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<String?>(null) }

    val onResult: (Uri?) -> Unit = { uri ->
        val content = pending
        if (uri != null && content != null) onSave(uri, content)
        pending = null
    }
    val txt = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain"), onResult)
    // octet-stream: document providers keep the .srt name as typed
    val srt = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream"), onResult)

    val base = TranscriptFormat.baseName(fileName)
    Box(modifier) {
        if (outlined) {
            OutlinedButton(onClick = { menu = true }, shapes = androidx.compose.material3.ButtonDefaults.shapes(), enabled = text.isNotBlank()) { Text("Save as…") }
        } else {
            TextButton(onClick = { menu = true }, shapes = androidx.compose.material3.ButtonDefaults.shapes(), enabled = text.isNotBlank()) { Text("Save as…") }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            ExportFormat.entries.forEach { format ->
                // timestamped formats need segments (older History entries have none)
                if (format != ExportFormat.TXT && segments.isEmpty()) return@forEach
                DropdownMenuItem(
                    text = { Text(format.label) },
                    onClick = {
                        menu = false
                        pending = if (format == ExportFormat.SRT) TranscriptFormat.srt(text, segments, audioDurationMs)
                        else TranscriptFormat.render(format, text, segments)
                        val name = "$base.${format.extension}"
                        if (format == ExportFormat.SRT) srt.launch(name) else txt.launch(name)
                    },
                )
            }
        }
    }
}
