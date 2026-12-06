package com.anywhere.transcript.transcription

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import com.anywhere.transcript.audio.AudioDecoder
import com.anywhere.transcript.data.DeviceTier
import com.anywhere.transcript.data.ModelInfo
import com.anywhere.transcript.data.ModelRepository
import com.anywhere.transcript.data.SettingsRepository
import com.anywhere.transcript.data.db.HistoryEntry
import com.anywhere.transcript.engine.BackendDevice
import com.anywhere.transcript.engine.QnnWhisperEngine
import com.anywhere.transcript.engine.QwenAsrEngine
import com.anywhere.transcript.engine.TranslatorEngine
import com.anywhere.transcript.engine.TranscriptionCallback
import com.anywhere.transcript.engine.WhisperEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.IOException

/**
 * Runs the full pipeline for one file: pick model/backend → open decoder →
 * windowed transcription (streaming partials, cancellable) → history.
 * Two engines: whisper.cpp (v1, CPU/OpenCL/Hexagon-ggml) and QNN turbo (v2, NPU).
 */
class TranscriptionCoordinator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val settingsRepo: SettingsRepository,
    private val modelRepo: ModelRepository,
    private val historyDao: com.anywhere.transcript.data.db.HistoryDao,
) {
    private var job: Job? = null
    private var backendOverride: String? = null

    /** True while a job is running (only one job at a time shares the bus). */
    val isBusy: Boolean
        @Synchronized get() = job?.isActive == true

    /**
     * Starts a job and returns its bus job id, or null when another job is
     * still running. The bus is reset synchronously, so observers never see
     * the previous job's terminal state attributed to this one.
     */
    @Synchronized
    fun start(uri: Uri, displayName: String, backendOverride: String? = null): Long? {
        if (job?.isActive == true) return null
        this.backendOverride = backendOverride
        val id = TranscriptionBus.reset()
        TranscriptionBus.update { it.copy(phase = JobPhase.PREPARING, fileName = displayName, progress = -1f) }
        job = scope.launch { run(uri, displayName) }
        return id
    }

    fun cancel() {
        TranscriptionBus.requestCancel()
    }

    private suspend fun run(uri: Uri, displayName: String) {
        val startedAt = SystemClock.elapsedRealtime()
        val bus = TranscriptionBus
        try {
            val s = settingsRepo.current()
            val tier = DeviceTier.fromNameOrNull(s.tierOverride) ?: detectTier()

            // Engine is chosen by the model, not just the preference: QNN
            // context-binary packages can ONLY run on the QNN engine, so a
            // selected qnn-* model routes there under every backend preference.
            // A "qnn" PREFERENCE also routes there when this chip has the
            // package — the Transcribe screen already labels that state
            // "QNN · Turbo fp16 (Hexagon NPU)", so the coordinator must
            // actually do it (a ggml model picked underneath is ignored).
            val model: ModelInfo? = modelRepo.selectedOrDefault(s, tier)
            val hexArch = com.anywhere.transcript.data.Hexagon.deviceArch()
            val qnnReadyHere = hexArch != null && QnnWhisperEngine.modelsReady(context, hexArch)
            // A Qwen3-ASR package always runs on its own engine, whatever the backend pref
            val useQwen = model?.id?.let { com.anywhere.transcript.data.ModelCatalog.isQwenPackage(it) } == true
            val useQnn = !useQwen && (
                backendOverride == "qnn" ||
                    model?.id?.startsWith("qnn-turbo") == true ||
                    (s.backendPref == "qnn" && qnnReadyHere)
                )
            var modelLabel: String
            var modelId: String
            var qnnArch = ""
            // Whisper-engine model path; stays null on the QNN path.
            var modelPath: String? = null
            if (useQwen) {
                qnnArch = com.anywhere.transcript.data.ModelCatalog.packageArch(model!!.id)
                if (!QwenAsrEngine.modelsReady(context, qnnArch)) {
                    bus.update {
                        it.copy(
                            phase = JobPhase.ERROR,
                            fileName = displayName,
                            error = "Qwen3-ASR files for this chip aren't downloaded. Get them from the Models tab.",
                            modelMissing = true,
                        )
                    }
                    return
                }
                modelId = model.id
                modelLabel = model.label
            } else if (useQnn) {
                qnnArch = model?.id?.removePrefix("qnn-turbo-")?.takeIf { it != model?.id }
                    ?: (hexArch ?: "v79")
                if (!QnnWhisperEngine.modelsReady(context, qnnArch)) {
                    bus.update {
                        it.copy(
                            phase = JobPhase.ERROR,
                            fileName = displayName,
                            error = "QNN model files aren't in the app's files/qnn/$qnnArch folder yet.",
                            modelMissing = true,
                        )
                    }
                    return
                }
                modelId = "qnn-turbo-$qnnArch"
                modelLabel = com.anywhere.transcript.data.ModelCatalog.byId[modelId]?.label
                    ?: "Large-V3-Turbo QNN ($qnnArch)"
            } else {
                // No usable ggml model: fail loudly (with a path to the Models
                // tab) instead of silently doing nothing — the old `?: return`
                // left the UI stuck in IDLE with a foreground service hanging.
                val m = model ?: run {
                    bus.update {
                        it.copy(
                            phase = JobPhase.ERROR,
                            fileName = displayName,
                            error = "No usable model. Download one from the Models tab first" +
                                " (or the QNN Turbo package for this chip).",
                            modelMissing = true,
                        )
                    }
                    return
                }
                if (!modelRepo.isDownloaded(m.id)) {
                    bus.update {
                        it.copy(
                            phase = JobPhase.ERROR,
                            fileName = displayName,
                            error = "Model “${m.label}” isn't downloaded yet. Get it from the Models tab.",
                            modelMissing = true,
                        )
                    }
                    return
                }
                modelId = m.id
                modelLabel = m.label
                modelPath = modelRepo.modelFile(m.id).absolutePath
            }

            val onNpu = useQnn || useQwen
            // "Translate to English" runs the NPU translator after transcription when it's
            // downloaded for this chip; the speech engines then transcribe in the spoken language
            val translatorId = hexArch?.let { com.anywhere.transcript.data.ModelCatalog.translatorFor(it)?.id }
            val useTranslator = s.translateToEnglish && s.language != "en" &&
                translatorId != null && modelRepo.isDownloaded(translatorId)
            val engineTranslate = s.translateToEnglish && !useTranslator
            var backend = if (onNpu) null else pickBackend(s.backendPref)
            bus.update {
                it.copy(
                    phase = JobPhase.PREPARING,
                    fileName = displayName,
                    modelId = modelId,
                    modelLabel = modelLabel,
                    backend = backend?.name ?: "QNN",
                )
            }
            Log.i(TAG, "job start: model=$modelId backend=${backend?.name ?: "QNN"} pref=${s.backendPref} tier=$tier")

            var ctx = 0L
            if (!onNpu) {
                ctx = WhisperEngine.createContext(
                    modelPath!!,
                    backend!!.name,
                    WhisperEngine.defaultThreads(),
                )
                if (ctx == 0L && backend.name != cpuDevice().name) {
                    // Backend init can fail at runtime (OEM-gated DSP sessions,
                    // flaky GPU drivers): retry on CPU instead of killing the
                    // job — the README promises automatic CPU fallback.
                    Log.w(TAG, "context init failed on ${backend.name}, retrying on CPU")
                    // GPU init may have left the shim half-loaded; make sure
                    // the CPU retry can't trip over it
                    WhisperEngine.setOpenclEnabled(false)
                    backend = cpuDevice()
                    ctx = WhisperEngine.createContext(
                        modelPath!!,
                        backend.name,
                        WhisperEngine.defaultThreads(),
                    )
                    if (ctx != 0L) bus.update { it.copy(backend = backend.name) }
                }
                if (ctx == 0L) {
                    bus.update {
                        it.copy(phase = JobPhase.ERROR, error = "Could not load model “$modelLabel”.")
                    }
                    return
                }
            }
            if (useQwen && !QwenAsrEngine.initIfNeeded(context, qnnArch)) {
                bus.update {
                    it.copy(phase = JobPhase.ERROR, error = "Qwen3-ASR couldn't start on the NPU (logcat tag QwenAsr).")
                }
                return
            }
            if (useQnn && !QnnWhisperEngine.initIfNeeded(context, qnnArch)) {
                bus.update {
                    it.copy(phase = JobPhase.ERROR, error = "QNN init failed — see logcat (tag QnnWhisper).")
                }
                return
            }

            val decoder = AudioDecoder(context.applicationContext)
            val segments = mutableListOf<TranscriptSegment>()
            val text = StringBuilder()
            var audioMs = 0L
            var skippedMs = 0L
            try {
                val opened = decoder.open(uri)
                audioMs = maxOf(opened.durationMs, 0L)
                bus.update { it.copy(phase = JobPhase.DECODING, progress = -1f) }

                // 30 s windows on every engine: whisper decodes in 30 s chunks
                // anyway, progress moves per window, and a window the decoder
                // gets stuck on (see STALL_MS) costs at most 30 s of audio.
                // Qwen3-ASR's decoder context holds 24 s of audio per pass
                val windowSec = if (useQwen) QwenAsrEngine.WINDOW_SEC else 30
                val totalMs = opened.durationMs
                var windowStartMs = 0L

                while (true) {
                    if (TranscriptionBus.cancelRequested) break
                    val window = decoder.nextWindow(windowSec) { TranscriptionBus.cancelRequested } ?: break
                    val windowMs = window.size / 16L
                    bus.update {
                        it.copy(
                            phase = JobPhase.TRANSCRIBING,
                            transcribeStartedAt = it.transcribeStartedAt.takeIf { t -> t != 0L }
                                ?: SystemClock.elapsedRealtime(),
                        )
                    }

                    if (useQwen) {
                        val windowText = QwenAsrEngine.transcribeWindow(
                            window,
                            s.language.ifBlank { "auto" },
                            onPartialText = { partial ->
                                val currentText = if (text.isEmpty()) partial.trim() else "${text.toString().trim()} ${partial.trim()}"
                                bus.update { it.copy(partialText = currentText) }
                            },
                            isCancelled = { TranscriptionBus.cancelRequested },
                        )
                        if (TranscriptionBus.cancelRequested) break
                        if (windowText.isNotEmpty()) {
                            segments.add(TranscriptSegment(windowStartMs, windowStartMs + windowMs, windowText))
                            text.append(windowText).append(' ')
                        }
                        bus.update { it.copy(partialText = text.toString().trim()) }
                    } else if (useQnn) {
                        // live partials stream into the UI; the authoritative window
                        // text is appended once the window's decode finishes
                        val windowText = QnnWhisperEngine.transcribeWindow(
                            context,
                            window,
                            s.language.ifBlank { "auto" },
                            translate = engineTranslate,
                            onPartialText = { partialWindowText ->
                                val currentText = if (text.isEmpty()) partialWindowText.trim() else "${text.toString().trim()} ${partialWindowText.trim()}"
                                bus.update { it.copy(partialText = currentText) }
                            },
                            isCancelled = { TranscriptionBus.cancelRequested },
                        )
                        if (TranscriptionBus.cancelRequested) break
                        if (windowText.isNotEmpty()) {
                            segments.add(TranscriptSegment(windowStartMs, windowStartMs + windowMs, windowText))
                            text.append(windowText).append(' ')
                        }
                        bus.update { it.copy(partialText = text.toString().trim()) }
                        val (peak, rms) = levels(window)
                        Log.i(
                            TAG,
                            "window done (QNN): sec=${window.size / 16000.0} peak=${"%.3f".format(peak)} rms=${"%.4f".format(rms)} chars=${windowText.length}",
                        )
                    } else {
                        // Watchdog: on some audio (music, a wrongly guessed
                        // language) the decoder loops, retrying the same chunk
                        // at rising temperatures. On the NPU that's seconds; on
                        // the CPU it's many minutes with no visible progress.
                        // Give up on a window that makes no progress for STALL_MS.
                        var lastActivity = SystemClock.elapsedRealtime()
                        var stalled = false
                        val cb = object : TranscriptionCallback {
                            override fun onProgress(percent: Int) {
                                lastActivity = SystemClock.elapsedRealtime()
                                val frac = if (totalMs > 0) {
                                    ((windowStartMs + windowMs * percent / 100.0) / totalMs).coerceIn(0.0, 0.999)
                                } else {
                                    0.999
                                }
                                bus.update { it.copy(progress = frac.toFloat()) }
                            }

                            override fun onSegment(startMs: Long, endMs: Long, segText: String): Boolean {
                                lastActivity = SystemClock.elapsedRealtime()
                                val trimmed = segText.trim()
                                if (trimmed.isNotEmpty()) {
                                    segments.add(TranscriptSegment(startMs + windowStartMs, endMs + windowStartMs, trimmed))
                                    text.append(trimmed).append(' ')
                                    bus.update { it.copy(partialText = text.toString().trim()) }
                                }
                                return true
                            }

                            override fun shouldContinue(): Boolean {
                                if (TranscriptionBus.cancelRequested) return false
                                if (SystemClock.elapsedRealtime() - lastActivity > STALL_MS) {
                                    stalled = true
                                    return false
                                }
                                return true
                            }
                        }

                        val ok = WhisperEngine.transcribe(ctx, window, WhisperEngine.whisperLanguage(s.language), engineTranslate, cb)
                        val (peak, rms) = levels(window)
                        Log.i(
                            TAG,
                            "window done: sec=${window.size / 16000.0} peak=${"%.3f".format(peak)} rms=${"%.4f".format(rms)} segments=${segments.size} ok=$ok",
                        )
                        if (!ok) {
                            if (TranscriptionBus.cancelRequested) break
                            if (stalled) {
                                Log.w(TAG, "window at ${windowStartMs}ms stalled for ${STALL_MS / 1000}s, skipping it")
                                skippedMs += windowMs
                            } else {
                                throw IOException("Whisper failed to transcribe this audio")
                            }
                        }
                    }

                    windowStartMs += windowMs
                    if (totalMs > 0) {
                        bus.update {
                            it.copy(progress = (windowStartMs.toDouble() / totalMs).coerceIn(0.0, 0.999).toFloat())
                        }
                    }
                }
            } finally {
                decoder.close()
                if (ctx != 0L) WhisperEngine.destroyContext(ctx)
            }

            if (TranscriptionBus.cancelRequested) {
                bus.update { it.copy(phase = JobPhase.CANCELLED) }
                return
            }
            Log.i(TAG, "done: segments=${segments.size} chars=${text.length} audioMs=$audioMs")

            var outSegments: List<TranscriptSegment> = segments.toList()
            var outText = text.toString().trim()
            var translateNote: String? = null
            var original: Pair<String, List<TranscriptSegment>>? = null
            if (s.translateToEnglish && !useTranslator && useQwen && s.language != "en") {
                translateNote = "Qwen3-ASR can't translate by itself. Get the Translator from the Models tab."
            }
            if (useTranslator && outSegments.isNotEmpty()) {
                // the NPU's address space can't hold a speech model and the translator at once
                QwenAsrEngine.release()
                QnnWhisperEngine.release()
                bus.update { it.copy(translating = true, progress = 0f) }
                if (!TranslatorEngine.initIfNeeded(context, hexArch!!)) {
                    translateNote = "The translator couldn't start on the NPU, so this is the original-language transcript."
                } else {
                    try {
                        val groups = groupForTranslation(outSegments)
                        val done = ArrayList<TranscriptSegment>()
                        for ((i, g) in groups.withIndex()) {
                            if (TranscriptionBus.cancelRequested) break
                            val en = TranslatorEngine.translate(g.text) { TranscriptionBus.cancelRequested }
                            if (en.isNotBlank()) done.add(TranscriptSegment(g.startMs, g.endMs, en))
                            bus.update {
                                it.copy(progress = (i + 1f) / groups.size, partialText = done.joinToString(" ") { d -> d.text })
                            }
                        }
                        if (done.isEmpty() && !TranscriptionBus.cancelRequested) {
                            // never trade a real transcript for nothing
                            Log.w(TAG, "translator returned nothing for ${groups.size} group(s)")
                            translateNote = "The translator returned nothing, so this is the original-language transcript."
                        } else {
                            original = outText to outSegments
                            outSegments = done
                            outText = done.joinToString(" ") { it.text }
                        }
                    } finally {
                        TranslatorEngine.release()
                    }
                }
                bus.update { it.copy(translating = false) }
                if (TranscriptionBus.cancelRequested) {
                    bus.update { it.copy(phase = JobPhase.CANCELLED) }
                    return
                }
            }

            val unsaved = TranscriptResult(
                text = outText,
                segments = outSegments,
                fileName = displayName,
                modelId = modelId,
                modelLabel = modelLabel,
                backend = backend?.name ?: "QNN",
                language = s.language,
                audioDurationMs = maxOf(audioMs, segments.lastOrNull()?.endMs ?: 0L),
                processingMs = SystemClock.elapsedRealtime() - startedAt, // includes translation
                originalText = original?.first,
                originalSegments = original?.second.orEmpty(),
            )

            val historyId = historyDao.insert(
                HistoryEntry(
                    fileName = unsaved.fileName,
                    text = unsaved.text,
                    language = unsaved.language,
                    modelId = unsaved.modelId,
                    modelLabel = unsaved.modelLabel,
                    backend = unsaved.backend,
                    audioDurationMs = unsaved.audioDurationMs,
                    processingMs = unsaved.processingMs,
                    createdAt = System.currentTimeMillis(),
                    segmentsJson = TranscriptFormat.encodeSegments(unsaved.segments),
                    originalText = unsaved.originalText,
                    originalSegmentsJson = unsaved.originalText?.let { TranscriptFormat.encodeSegments(unsaved.originalSegments) },
                ),
            )
            val result = unsaved.copy(historyId = historyId)
            // Auto-export (Settings): drop a .txt/.srt next to the user's
            // other files, e.g. a Syncthing folder. Never fails the job.
            val exportedAs = s.autoExportUri?.let { tree ->
                com.anywhere.transcript.data.TranscriptExporter.exportToFolder(
                    context,
                    tree,
                    displayName,
                    ExportFormat.fromKey(s.exportFormat),
                    result.text,
                    result.segments,
                    result.audioDurationMs,
                ) ?: run {
                    Log.w(TAG, "auto-export failed")
                    null
                }
            }
            val exportFailed = s.autoExportUri != null && exportedAs == null
            bus.update {
                it.copy(
                    phase = JobPhase.DONE,
                    result = result,
                    progress = 1f,
                    partialText = result.text,
                    exportedAs = exportedAs,
                    error = listOfNotNull(
                        if (skippedMs > 0) {
                            "Skipped ${com.anywhere.transcript.ui.components.Format.duration(skippedMs)} of audio the model " +
                                "got stuck on. Setting the language in Settings usually helps."
                        } else null,
                        if (exportFailed) "Auto-export failed. Check the folder in Settings." else null,
                        translateNote,
                    ).joinToString("\n").ifEmpty { null },
                )
            }
        } catch (ce: CancellationException) {
            bus.update { it.copy(phase = JobPhase.CANCELLED) }
        } catch (t: Throwable) {
            Log.e(TAG, "transcription failed", t)
            bus.update {
                it.copy(phase = JobPhase.ERROR, error = t.message ?: t.javaClass.simpleName)
            }
        }
    }

    /**
     * Joins consecutive segments into blocks of about 20 s (or ~400 characters) so the
     * translator sees whole sentences; each block keeps its time span for subtitles.
     */
    private fun groupForTranslation(segments: List<TranscriptSegment>): List<TranscriptSegment> {
        val out = ArrayList<TranscriptSegment>()
        var cur: TranscriptSegment? = null
        for (seg in segments) {
            val c = cur
            cur = if (c == null) {
                seg
            } else if (seg.endMs - c.startMs <= 20_000 && c.text.length + seg.text.length <= 400) {
                TranscriptSegment(c.startMs, seg.endMs, "${c.text} ${seg.text}")
            } else {
                out.add(c)
                seg
            }
        }
        cur?.let(out::add)
        return out
    }

    /** Peak and RMS of a window for logging, without boxing millions of samples. */
    private fun levels(window: FloatArray): Pair<Float, Float> {
        if (window.isEmpty()) return 0f to 0f
        var peak = 0f
        var sum = 0.0
        for (v in window) {
            val a = kotlin.math.abs(v)
            if (a > peak) peak = a
            sum += v * v
        }
        return peak to kotlin.math.sqrt(sum / window.size).toFloat()
    }

    private fun detectTier(): DeviceTier {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return DeviceTier.detect(info.totalMem)
    }

    private fun pickBackend(pref: String): BackendDevice {
        // The OpenCL shim is opt-in (uncatchable aborts on some OEM drivers).
        // A GPUOpenCL device sits in ggml's registry even while the shim is
        // disabled — using it then aborts natively — so GPU only counts as
        // "available" once the user opted in (settings side-channel flag).
        val gpuAllowed = context.getSharedPreferences("engine_flags", Context.MODE_PRIVATE)
            .getBoolean("opencl_enabled", false)
        val gpu = if (gpuAllowed) {
            WhisperEngine.gpuBackends()
                .firstOrNull { !it.name.startsWith("HTP") && !it.name.contains("Hexagon", true) }
        } else null
        // No direct-NPU dispatch: the HTP runs precompiled graphs only and app
        // DSP sessions are OEM-gated. The NPU is reached exclusively via the
        // QNN engine (precompiled context binaries). Legacy "npu"/"qnn" prefs
        // land here only for ggml models on chips without the QNN package →
        // same as auto.
        return when (pref) {
            "gpu" -> (gpu ?: cpuDevice()).also {
                WhisperEngine.setOpenclEnabled(gpu != null)
            }
            "cpu" -> cpuDevice()
            else -> gpu ?: cpuDevice()
        }
    }

    private fun cpuDevice(): BackendDevice =
        WhisperEngine.backends().firstOrNull { it.kind == "cpu" }
            ?: BackendDevice("CPU", "CPU", "cpu")

    private companion object {
        const val TAG = "Transcription"
        /** A window with no progress for this long is abandoned (decoder loop). */
        const val STALL_MS = 180_000L
    }
}
