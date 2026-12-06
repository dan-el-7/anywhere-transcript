package com.anywhere.transcript.transcription

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TranscriptionQueueTest {

    private fun files(vararg names: String) = names.map { Triple<Any, String, String?>("uri:$it", it, null) }

    @Test
    fun runsInOrderAndTracksStatus() {
        val q = TranscriptionQueueState()
        q.enqueue(files("a", "b", "c"))
        val a = q.takeNext()!!
        assertEquals("a", a.name)
        q.attachJob(a.id, 10)
        assertEquals(a.id, q.byJob(10)?.id)
        q.finish(a.id, QueueStatus.DONE, words = 5)
        assertEquals("b", q.takeNext()!!.name)
        assertEquals(1, q.pendingCount())
        assertEquals(listOf(QueueStatus.DONE, QueueStatus.RUNNING, QueueStatus.PENDING), q.items.value.map { it.status })
        assertEquals(5, q.items.value.first().words)
    }

    @Test
    fun cancelPendingSkipsOnlyWaitingFiles() {
        val q = TranscriptionQueueState()
        q.enqueue(files("a", "b", "c"))
        q.takeNext()
        q.cancelPending()
        assertEquals(listOf(QueueStatus.RUNNING, QueueStatus.CANCELLED, QueueStatus.CANCELLED), q.items.value.map { it.status })
        assertNull(q.takeNext())
    }

    @Test
    fun removeDropsOnlyPendingFiles() {
        val q = TranscriptionQueueState()
        val (a, b) = q.enqueue(files("a", "b"))
        q.takeNext()
        q.remove(a.id) // running: stays
        q.remove(b.id)
        assertEquals(listOf("a"), q.items.value.map { it.name })
    }

    @Test
    fun requeuePutsAFileBackInLine() {
        val q = TranscriptionQueueState()
        q.enqueue(files("a"))
        val a = q.takeNext()!!
        q.requeue(a.id)
        assertEquals(a.id, q.takeNext()?.id)
    }

    @Test
    fun newBatchAfterAFinishedOneStartsClean() {
        val q = TranscriptionQueueState()
        val (a) = q.enqueue(files("a"))
        q.takeNext()
        q.finish(a.id, QueueStatus.DONE)
        q.enqueue(files("b"))
        assertEquals(listOf("b"), q.items.value.map { it.name })
        // while one is still running, new files are appended instead
        q.takeNext()
        q.enqueue(files("c"))
        assertEquals(listOf("b", "c"), q.items.value.map { it.name })
    }
}
