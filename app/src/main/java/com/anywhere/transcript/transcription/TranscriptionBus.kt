package com.anywhere.transcript.transcription

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class JobPhase { IDLE, PREPARING, DECODING, TRANSCRIBING, DONE, ERROR, CANCELLED }

data class TranscriptSegment(val startMs: Long, val endMs: Long, val text: String)

data class TranscriptResult(
    val text: String,
    val segments: List<TranscriptSegment>,
    val fileName: String,
    val modelId: String,
    val modelLabel: String,
    val backend: String,
    val language: String,
    val audioDurationMs: Long,
    val processingMs: Long,
    /** Row id of the History entry this result was saved as (null until saved). */
    val historyId: Long? = null,
    /** Original-language transcript when [text] is the Translator's English; null otherwise. */
    val originalText: String? = null,
    val originalSegments: List<TranscriptSegment> = emptyList(),
)

data class TranscriptionUiState(
    /** Identifies the job this state belongs to; bumped by [TranscriptionBus.reset]. */
    val jobId: Long = 0L,
    val phase: JobPhase = JobPhase.IDLE,
    val fileName: String = "",
    val modelId: String = "",
    val modelLabel: String = "",
    val backend: String = "",
    val progress: Float = 0f,
    val partialText: String = "",
    /** The transcript is done and is being translated to English (progress = translation). */
    val translating: Boolean = false,
    val result: TranscriptResult? = null,
    val error: String? = null,
    /** Set when the error is "no model downloaded yet" so the UI can offer a shortcut. */
    val modelMissing: Boolean = false,
    /** elapsedRealtime when transcription (not model loading) began; 0 = not yet. */
    val transcribeStartedAt: Long = 0L,
    /** Name of the file written by auto-export, if any. */
    val exportedAs: String? = null,
) {
    /**
     * Rough time left, extrapolated from progress so far. Null until there is
     * enough progress (5%) and time (3 s) to make the guess meaningful.
     */
    fun etaMs(now: Long = android.os.SystemClock.elapsedRealtime()): Long? {
        if (transcribeStartedAt == 0L || progress < 0.05f || progress >= 1f) return null
        val elapsed = now - transcribeStartedAt
        if (elapsed < 3_000L) return null
        return (elapsed * (1f - progress) / progress).toLong()
    }
}

/** Process-wide transcription state shared between the foreground service and the UI. */
object TranscriptionBus {
    private val _state = MutableStateFlow(TranscriptionUiState())
    val state: StateFlow<TranscriptionUiState> = _state.asStateFlow()

    @Volatile
    var cancelRequested = false
        private set

    fun update(transform: (TranscriptionUiState) -> TranscriptionUiState) {
        _state.update(transform)
    }

    fun requestCancel() {
        cancelRequested = true
    }

    /**
     * Clears the state for a new job (or for dismissal) and returns the new
     * job id. Observers (the FGS, the Record tab) compare ids so a stale
     * DONE/ERROR from a previous job is never mistaken for the current one.
     */
    @Synchronized
    fun reset(): Long {
        cancelRequested = false
        val next = _state.value.jobId + 1
        _state.value = TranscriptionUiState(jobId = next)
        return next
    }

    val isActive: Boolean
        get() = _state.value.phase.let {
            it == JobPhase.PREPARING || it == JobPhase.DECODING || it == JobPhase.TRANSCRIBING
        }
}
