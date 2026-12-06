package com.anywhere.transcript.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import com.anywhere.transcript.transcription.ExportFormat
import com.anywhere.transcript.transcription.TranscriptFormat
import com.anywhere.transcript.transcription.TranscriptSegment

/** Writes transcripts to user-chosen documents (Save as…) or into the auto-export folder. */
object TranscriptExporter {

    private const val TAG = "Export"

    /** Writes [content] to a document the user created via the Save dialog. */
    fun writeTo(context: Context, uri: Uri, content: String): Boolean = runCatching {
        context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
            ?: error("could not open $uri")
        true
    }.getOrElse {
        Log.w(TAG, "save failed", it)
        false
    }

    /**
     * Creates "<audio name>.<ext>" in the auto-export folder (the provider adds
     * " (1)" on name clashes) and writes the transcript. Returns the file's
     * display name, or null on failure (folder removed, permission revoked…).
     */
    fun exportToFolder(
        context: Context,
        treeUri: String,
        audioFileName: String,
        format: ExportFormat,
        text: String,
        segments: List<TranscriptSegment>,
        audioDurationMs: Long,
    ): String? = runCatching {
        val tree = Uri.parse(treeUri)
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val name = "${TranscriptFormat.baseName(audioFileName)}.${format.extension}"
        // octet-stream keeps our extension verbatim (providers don't all know .srt)
        val mime = if (format == ExportFormat.SRT) "application/octet-stream" else format.mime
        val doc = DocumentsContract.createDocument(context.contentResolver, parent, mime, name)
            ?: error("createDocument returned null")
        val content = if (format == ExportFormat.SRT) TranscriptFormat.srt(text, segments, audioDurationMs)
        else TranscriptFormat.render(format, text, segments)
        if (!writeTo(context, doc, content)) error("write failed")
        name
    }.getOrElse {
        Log.w(TAG, "auto-export failed", it)
        null
    }

    /** Human-readable folder name for Settings ("Documents/Transcripts"). */
    fun folderLabel(treeUri: String?): String? {
        if (treeUri == null) return null
        return runCatching {
            val id = DocumentsContract.getTreeDocumentId(Uri.parse(treeUri)) // e.g. "primary:Documents/Transcripts"
            val path = id.substringAfter(':', id)
            path.ifBlank { "Internal storage" }
        }.getOrNull()
    }
}
