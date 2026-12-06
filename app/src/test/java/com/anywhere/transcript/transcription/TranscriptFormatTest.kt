package com.anywhere.transcript.transcription

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptFormatTest {

    private val segs = listOf(
        TranscriptSegment(0L, 2_500L, "Hallo zusammen."),
        TranscriptSegment(2_500L, 65_040L, "Wie geht's?"),
    )

    @Test
    fun srtTimeFormat() {
        assertEquals("00:00:00,000", TranscriptFormat.srtTime(0))
        assertEquals("00:01:05,040", TranscriptFormat.srtTime(65_040))
        assertEquals("01:00:00,001", TranscriptFormat.srtTime(3_600_001))
    }

    @Test
    fun srtHasNumberedCues() {
        val srt = TranscriptFormat.srt("ignored", segs)
        assertEquals(
            "1\n00:00:00,000 --> 00:00:02,500\nHallo zusammen.\n\n" +
                "2\n00:00:02,500 --> 00:01:05,040\nWie geht's?\n",
            srt,
        )
    }

    @Test
    fun srtWithoutSegmentsIsOneCue() {
        val srt = TranscriptFormat.srt("Just text", emptyList(), totalMs = 4_000)
        assertTrue(srt.startsWith("1\n00:00:00,000 --> 00:00:04,000\nJust text"))
    }

    @Test
    fun timestampedText() {
        assertEquals("[0:00] Hallo zusammen.\n[0:02] Wie geht's?", TranscriptFormat.timestamped("x", segs))
        assertEquals("plain", TranscriptFormat.timestamped("plain", emptyList()))
    }

    @Test
    fun segmentsRoundTrip() {
        val json = TranscriptFormat.encodeSegments(segs)
        assertEquals(segs, TranscriptFormat.decodeSegments(json))
        assertEquals(emptyList<TranscriptSegment>(), TranscriptFormat.decodeSegments(null))
        assertEquals(emptyList<TranscriptSegment>(), TranscriptFormat.decodeSegments("not json"))
    }

    @Test
    fun baseNameIsFileSystemSafe() {
        assertEquals("memo", TranscriptFormat.baseName("memo.m4a"))
        assertEquals("Recording 10_42 AM", TranscriptFormat.baseName("Recording 10:42 AM"))
        assertEquals("a_b", TranscriptFormat.baseName("a/b.mp3"))
    }

    @Test
    fun formatKeysRoundTrip() {
        ExportFormat.entries.forEach { assertEquals(it, ExportFormat.fromKey(it.key)) }
        assertEquals(ExportFormat.TXT, ExportFormat.fromKey("unknown"))
    }

    @Test
    fun lengthLabelCountsWordsOrCharacters() {
        assertEquals("3 words", TranscriptFormat.lengthLabel("Hello there, world."))
        assertEquals("1 word", TranscriptFormat.lengthLabel("Hello"))
        assertEquals("13 characters", TranscriptFormat.lengthLabel("甚至出现交易几乎停滞的情况。"))
        assertEquals("10 characters", TranscriptFormat.lengthLabel("今日はとても暑いです"))
        assertEquals("2 words", TranscriptFormat.lengthLabel("안녕하세요 여러분"))
        assertEquals("0 words", TranscriptFormat.lengthLabel(""))
    }
}
