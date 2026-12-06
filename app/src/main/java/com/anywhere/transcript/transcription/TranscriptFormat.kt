package com.anywhere.transcript.transcription

import org.json.JSONArray
import java.util.Locale

/** Export formats for a finished transcript. */
enum class ExportFormat(val key: String, val label: String, val extension: String, val mime: String) {
    TXT("txt", "Text (.txt)", "txt", "text/plain"),
    TXT_TIMESTAMPS("txt_ts", "Text with timestamps (.txt)", "txt", "text/plain"),
    SRT("srt", "Subtitles (.srt)", "srt", "application/x-subrip"),
    ;

    companion object {
        fun fromKey(key: String?): ExportFormat = entries.firstOrNull { it.key == key } ?: TXT
    }
}

/** Plain text, timestamped text and SRT renderings, plus segment (de)serialization for History. */
object TranscriptFormat {

    fun render(format: ExportFormat, text: String, segments: List<TranscriptSegment>): String = when (format) {
        ExportFormat.TXT -> text
        ExportFormat.TXT_TIMESTAMPS -> timestamped(text, segments)
        ExportFormat.SRT -> srt(text, segments)
    }

    /** "[0:05] text" per segment; falls back to the plain text when no segments exist. */
    /**
     * "12 words", or "14 characters" for text in scripts written without spaces (Chinese,
     * Japanese, Thai, …), where splitting on spaces would count a whole sentence as one word.
     */
    fun lengthLabel(text: String): String {
        var chars = 0
        val rest = StringBuilder()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (Character.UnicodeScript.of(cp) in UNSPACED) { chars++; rest.append(' ') } else rest.appendCodePoint(cp)
            i += Character.charCount(cp)
        }
        val words = rest.split(WHITESPACE).count { w -> w.any { it.isLetterOrDigit() } }
        return if (chars > words) plural(chars, "character") else plural(words, "word")
    }

    private fun plural(n: Int, unit: String) = if (n == 1) "1 $unit" else "$n ${unit}s"

    private val WHITESPACE = Regex("\\s+")
    private val UNSPACED = setOf(
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA,
        Character.UnicodeScript.THAI, Character.UnicodeScript.LAO, Character.UnicodeScript.KHMER,
        Character.UnicodeScript.MYANMAR, Character.UnicodeScript.TIBETAN,
    )

    fun timestamped(text: String, segments: List<TranscriptSegment>): String =
        if (segments.isEmpty()) text
        else segments.joinToString("\n") { "[${clock(it.startMs)}] ${it.text}" }

    /** SubRip subtitles. Without segments, the whole text becomes one cue. */
    fun srt(text: String, segments: List<TranscriptSegment>, totalMs: Long = 0L): String {
        val cues = segments.ifEmpty {
            if (text.isBlank()) emptyList() else listOf(TranscriptSegment(0L, maxOf(totalMs, 1000L), text))
        }
        return buildString {
            cues.forEachIndexed { i, seg ->
                val end = if (seg.endMs > seg.startMs) seg.endMs else seg.startMs + 1000L
                append(i + 1).append('\n')
                append(srtTime(seg.startMs)).append(" --> ").append(srtTime(end)).append('\n')
                append(seg.text.trim()).append("\n\n")
            }
        }.trimEnd() + "\n"
    }

    /** 00:01:02,345 */
    fun srtTime(ms: Long): String {
        val t = ms.coerceAtLeast(0L)
        return String.format(
            Locale.US, "%02d:%02d:%02d,%03d",
            t / 3_600_000, (t / 60_000) % 60, (t / 1000) % 60, t % 1000,
        )
    }

    /** 1:02 or 1:02:03 */
    fun clock(ms: Long): String {
        val s = ms.coerceAtLeast(0L) / 1000
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
        else String.format(Locale.US, "%d:%02d", m, sec)
    }

    /** Compact JSON: [[startMs, endMs, "text"], …] */
    fun encodeSegments(segments: List<TranscriptSegment>): String {
        val arr = JSONArray()
        segments.forEach { arr.put(JSONArray().put(it.startMs).put(it.endMs).put(it.text)) }
        return arr.toString()
    }

    fun decodeSegments(json: String?): List<TranscriptSegment> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            (0 until arr.length()).map { i ->
                val s = arr.getJSONArray(i)
                TranscriptSegment(s.getLong(0), s.getLong(1), s.getString(2))
            }
        }.getOrDefault(emptyList())
    }

    /** A file-system-safe base name derived from the source audio name ("memo.m4a" → "memo"). */
    fun baseName(fileName: String): String {
        val noExt = fileName.substringBeforeLast('.', fileName).ifBlank { fileName }
        return noExt.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().take(120).ifBlank { "transcript" }
    }
}
