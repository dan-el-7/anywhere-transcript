package com.anywhere.transcript.transcription

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptionBusTest {

    @Test
    fun resetIssuesNewJobIdAndClearsState() {
        TranscriptionBus.update { it.copy(phase = JobPhase.DONE, partialText = "old") }
        val before = TranscriptionBus.state.value.jobId
        val id = TranscriptionBus.reset()
        assertNotEquals(before, id)
        assertEquals(id, TranscriptionBus.state.value.jobId)
        assertEquals(JobPhase.IDLE, TranscriptionBus.state.value.phase)
        assertEquals("", TranscriptionBus.state.value.partialText)
    }

    @Test
    fun resetClearsCancelRequest() {
        TranscriptionBus.requestCancel()
        assertTrue(TranscriptionBus.cancelRequested)
        TranscriptionBus.reset()
        assertFalse(TranscriptionBus.cancelRequested)
    }

    @Test
    fun isActiveOnlyForRunningPhases() {
        TranscriptionBus.reset()
        for (phase in JobPhase.entries) {
            TranscriptionBus.update { it.copy(phase = phase) }
            val running = phase == JobPhase.PREPARING || phase == JobPhase.DECODING || phase == JobPhase.TRANSCRIBING
            assertEquals(phase.name, running, TranscriptionBus.isActive)
        }
        TranscriptionBus.reset()
    }
}
