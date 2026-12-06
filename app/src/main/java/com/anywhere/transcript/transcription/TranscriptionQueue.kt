package com.anywhere.transcript.transcription

import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class QueueStatus { PENDING, RUNNING, DONE, FAILED, CANCELLED }

/** One file in the batch. [uri] is typed as Any so the queue logic stays JVM-testable. */
data class QueueItem(
    val id: Long,
    val uri: Any,
    val name: String,
    val backendOverride: String? = null,
    val status: QueueStatus = QueueStatus.PENDING,
    /** Bus job id while/after it runs. */
    val jobId: Long? = null,
    val error: String? = null,
    val words: Int = 0,
    /** "12 words" / "14 characters" (see [TranscriptFormat.lengthLabel]); empty until done. */
    val lengthLabel: String = "",
    /** History entry the finished transcript was saved as, to reopen it from the queue. */
    val historyId: Long? = null,
) {
    val finished: Boolean get() = status == QueueStatus.DONE || status == QueueStatus.FAILED || status == QueueStatus.CANCELLED
    val androidUri: Uri get() = uri as Uri
}

/**
 * Process-wide batch queue. Files are transcribed one after another by
 * TranscriptionService; this only keeps the list and its statuses. A single
 * file is simply a batch of one.
 */
class TranscriptionQueueState {
    private val _items = MutableStateFlow<List<QueueItem>>(emptyList())
    val items: StateFlow<List<QueueItem>> = _items.asStateFlow()
    private var nextId = 1L

    @Synchronized
    fun enqueue(files: List<Triple<Any, String, String?>>): List<QueueItem> {
        // a fresh batch after the last one finished starts a clean list
        val keep = _items.value.takeUnless { list -> list.isNotEmpty() && list.all { it.finished } }.orEmpty()
        val added = files.map { (uri, name, backend) -> QueueItem(nextId++, uri, name, backend) }
        _items.value = keep + added
        return added
    }

    /** Next file to run, marked RUNNING; null when nothing waits. */
    @Synchronized
    fun takeNext(): QueueItem? {
        val next = _items.value.firstOrNull { it.status == QueueStatus.PENDING } ?: return null
        val running = next.copy(status = QueueStatus.RUNNING)
        _items.update { list -> list.map { if (it.id == next.id) running else it } }
        return running
    }

    @Synchronized
    fun attachJob(itemId: Long, jobId: Long) = edit(itemId) { it.copy(jobId = jobId) }

    /** Puts a RUNNING item back in line (its start was refused because the engine was busy). */
    @Synchronized
    fun requeue(itemId: Long) = edit(itemId) { it.copy(status = QueueStatus.PENDING, jobId = null) }

    @Synchronized
    fun finish(itemId: Long, status: QueueStatus, error: String? = null, words: Int = 0, historyId: Long? = null, lengthLabel: String = "") =
        edit(itemId) { it.copy(status = status, error = error, words = words, historyId = historyId, lengthLabel = lengthLabel) }

    /** Drops a file that hasn't started yet. */
    @Synchronized
    fun remove(itemId: Long) {
        _items.update { list -> list.filterNot { it.id == itemId && it.status == QueueStatus.PENDING } }
    }

    /** Skips everything still waiting (the running file is cancelled through the bus). */
    @Synchronized
    fun cancelPending() {
        _items.update { list -> list.map { if (it.status == QueueStatus.PENDING) it.copy(status = QueueStatus.CANCELLED) else it } }
    }

    @Synchronized
    fun clearFinished() {
        _items.update { list -> list.filterNot { it.finished } }
    }

    fun current(): QueueItem? = _items.value.firstOrNull { it.status == QueueStatus.RUNNING }
    fun pendingCount(): Int = _items.value.count { it.status == QueueStatus.PENDING }
    fun byJob(jobId: Long): QueueItem? = _items.value.firstOrNull { it.jobId == jobId }

    private fun edit(itemId: Long, f: (QueueItem) -> QueueItem) {
        _items.update { list -> list.map { if (it.id == itemId) f(it) else it } }
    }
}

/** The app's one queue. */
val TranscriptionQueue = TranscriptionQueueState()
