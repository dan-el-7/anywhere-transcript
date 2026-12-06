package com.anywhere.transcript.ui

import android.app.ActivityManager
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.anywhere.transcript.TranscriberApp
import com.anywhere.transcript.data.AppSettings
import com.anywhere.transcript.data.DeviceTier
import com.anywhere.transcript.data.ModelCatalog
import com.anywhere.transcript.data.ModelInfo
import com.anywhere.transcript.data.ModelStatus
import com.anywhere.transcript.data.db.HistoryEntry
import com.anywhere.transcript.engine.BackendDevice
import com.anywhere.transcript.engine.WhisperEngine
import com.anywhere.transcript.service.TranscriptionService
import com.anywhere.transcript.transcription.TranscriptionBus
import com.anywhere.transcript.transcription.TranscriptionUiState
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers

/** One-shot message for the app-wide snackbar; [action] runs when its button is tapped. */
data class UiMessage(
    val text: String,
    val actionLabel: String? = null,
    val action: (() -> Unit)? = null,
)

class AppViewModel(app: android.app.Application) : AndroidViewModel(app) {

    private val _messages = Channel<UiMessage>(Channel.BUFFERED)
    val messages: Flow<UiMessage> = _messages.receiveAsFlow()

    fun showMessage(msg: UiMessage) {
        _messages.trySend(msg)
    }

    private val graph: TranscriberApp get() = getApplication()

    val uiState: StateFlow<TranscriptionUiState> = TranscriptionBus.state

    val settings: StateFlow<AppSettings> = graph.settingsRepo.settings
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    val history: Flow<List<HistoryEntry>> = graph.db.historyDao().observeAll()

    val modelStates: StateFlow<Map<String, com.anywhere.transcript.data.ModelDownloadState>> =
        graph.modelRepo.states

    val customModels: StateFlow<List<ModelInfo>> = graph.customRepo.entries
        .map { list -> list.map { it.toModelInfo() } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _customModelError = MutableStateFlow<String?>(null)
    val customModelError: StateFlow<String?> = _customModelError.asStateFlow()

    private val autoTier = MutableStateFlow(detectTier())

    val effectiveTier: StateFlow<DeviceTier> =
        combine(settings, autoTier) { s, auto -> DeviceTier.fromNameOrNull(s.tierOverride) ?: auto }
            .stateIn(viewModelScope, SharingStarted.Eagerly, autoTier.value)

    val recommendedModel: StateFlow<ModelInfo> =
        effectiveTier.map { ModelCatalog.recommendedFor(it) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, ModelCatalog.recommendedFor(autoTier.value))

    /**
     * First-run onboarding: shows until dismissed or explicitly completed.
     * null until settings are read from disk — the splash screen stays up
     * meanwhile. (Defaulting to `true` flashed the Welcome screen on every
     * cold start, and its auto-download kicked off for returning users.)
     */
    val needsOnboarding: StateFlow<Boolean?> =
        graph.settingsRepo.settings.map { s -> !s.onboardingDone && s.modelId == null }
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Marks onboarding done; [modelId] is the picked model (null = skip). */
    fun finishOnboarding(modelId: String?) {
        viewModelScope.launch {
            if (modelId != null) {
                selectModel(modelId)
                if (modelId.startsWith("qnn-turbo")) graph.settingsRepo.setBackendPref("qnn")
            }
            graph.settingsRepo.setOnboardingDone(true)
        }
    }

    val engineInfo: String by lazy { runCatching { WhisperEngine.systemInfo() }.getOrElse { "unavailable" } }
    val backends: List<BackendDevice> by lazy { runCatching { WhisperEngine.backends() }.getOrElse { emptyList() } }

    // ---- transcription ----------------------------------------------------------

    /** The batch: every file picked or shared, with its status. */
    val queue = com.anywhere.transcript.transcription.TranscriptionQueue.items

    fun requestTranscribe(uri: Uri, displayName: String, backendOverride: String? = null) =
        requestTranscribeAll(listOf(uri to displayName), backendOverride)

    /**
     * Queues one or more files. They run one after another in the
     * foreground service; adding while a job runs simply extends the queue.
     */
    fun requestTranscribeAll(files: List<Pair<Uri, String>>, backendOverride: String? = null) {
        if (files.isEmpty()) return
        val model = graph.modelRepo.selectedOrDefault(settings.value, effectiveTier.value)
        val hexArch = com.anywhere.transcript.data.Hexagon.deviceArch()
        val qnnReadyHere = hexArch != null && com.anywhere.transcript.engine.QnnWhisperEngine.modelsReady(getApplication(), hexArch)
        val willUseQnn = backendOverride == "qnn" ||
            model?.id?.startsWith("qnn-turbo") == true ||
            (settings.value.backendPref == "qnn" && qnnReadyHere)
        if (!willUseQnn && model == null) {
            // Nothing usable on the whisper.cpp engine: fail visibly instead of
            // starting a service that would sit stuck in IDLE forever.
            if (!TranscriptionBus.isActive) {
                TranscriptionBus.update {
                    it.copy(
                        phase = com.anywhere.transcript.transcription.JobPhase.ERROR,
                        fileName = files.first().second,
                        error = "No usable model. Download one from the Models tab first" +
                            " (or the NPU package for this chip).",
                        modelMissing = true,
                    )
                }
            }
            return
        }
        val busy = graph.coordinator.isBusy || TranscriptionBus.isActive
        com.anywhere.transcript.transcription.TranscriptionQueue.enqueue(
            files.map { (uri, name) -> Triple<Any, String, String?>(uri, name, backendOverride) },
        )
        if (busy) {
            showMessage(
                UiMessage(
                    if (files.size == 1) "Added to the queue" else "Added ${files.size} files to the queue",
                ),
            )
        }
        val intent = Intent(getApplication(), TranscriptionService::class.java).apply {
            action = TranscriptionService.ACTION_START
        }
        ContextCompat.startForegroundService(getApplication(), intent)
    }

    /** Skips the file being transcribed; the rest of the queue carries on. */
    fun cancel() {
        TranscriptionBus.requestCancel()
    }

    /** Stops the current file and drops everything still waiting. */
    fun cancelAll() {
        com.anywhere.transcript.transcription.TranscriptionQueue.cancelPending()
        TranscriptionBus.requestCancel()
    }

    fun removeFromQueue(itemId: Long) = com.anywhere.transcript.transcription.TranscriptionQueue.remove(itemId)

    fun dismissResult() {
        if (!TranscriptionBus.isActive) {
            TranscriptionBus.reset()
            com.anywhere.transcript.transcription.TranscriptionQueue.clearFinished()
        }
    }

    // ---- models -----------------------------------------------------------------

    fun download(model: ModelInfo) = graph.modelRepo.download(model)
    fun cancelDownload(modelId: String) = graph.modelRepo.cancel(modelId)
    fun deleteModel(modelId: String) = graph.modelRepo.delete(modelId)
    fun diskUsageBytes(): Long = graph.modelRepo.diskUsageBytes()
    fun isDownloaded(modelId: String): Boolean = graph.modelRepo.isDownloaded(modelId)
    fun rescanModels() = graph.modelRepo.rescan()

    fun selectModel(modelId: String?) {
        viewModelScope.launch { graph.settingsRepo.setModelId(modelId) }
    }

    fun selectedModel(): ModelInfo? =
        graph.modelRepo.selectedOrDefault(settings.value, effectiveTier.value)

    // ---- custom models -----------------------------------------------------------

    fun addCustomModel(url: String, onAdded: () -> Unit = {}) {
        viewModelScope.launch {
            val added = graph.customRepo.addUrl(url)
            _customModelError.value = if (added == null) {
                "Enter a valid https://…/model.bin URL (or it's already in the list)"
            } else {
                download(added.toModelInfo())
                onAdded()
                null
            }
        }
    }

    private val _importing = MutableStateFlow(false)
    /** A model file is being copied/extracted (can take a while for GB-sized files). */
    val importing: StateFlow<Boolean> = _importing.asStateFlow()

    fun clearCustomModelError() {
        _customModelError.value = null
    }

    fun importModel(uri: Uri) {
        if (_importing.value) return
        _importing.value = true
        _customModelError.value = null
        viewModelScope.launch {
            try {
                importModelInternal(uri)
            } finally {
                _importing.value = false
            }
        }
    }

    private suspend fun importModelInternal(uri: Uri) {
        val app = getApplication<Application>()
        val name = (com.anywhere.transcript.ui.components.displayName(app, uri) ?: "imported")
            .replace(Regex("[^A-Za-z0-9._ -]"), "_")

        // QNN context-binary package (AI Hub zip): extract to files/qnn/<arch>
        if (name.endsWith(".zip", true)) {
            importQnnZip(uri, name)
            return
        }

        val fileName = if (name.endsWith(".bin", true)) name else "$name.bin"
        // Copy on IO: models are hundreds of MB to GBs — doing this on the
        // main thread froze the UI (ANR) for the whole copy.
        val error: String? = withContext(Dispatchers.IO) {
            val dst = graph.modelRepo.modelFile("import-tmp").parentFile!!.resolve(fileName)
            val tmp = java.io.File(dst.parentFile, "$fileName.import")
            try {
                val input = app.contentResolver.openInputStream(uri)
                    ?: return@withContext "Could not read the selected file"
                input.use { i -> tmp.outputStream().use { i.copyTo(it, 256 * 1024) } }
                when {
                    tmp.length() < 1_000_000 -> "That file is too small to be a Whisper model."
                    !isGgmlFile(tmp) -> "That doesn't look like a ggml Whisper model (.bin) or a QNN package (.zip)."
                    else -> {
                        if (!tmp.renameTo(dst)) {
                            tmp.copyTo(dst, overwrite = true)
                        }
                        null
                    }
                }
            } catch (t: Throwable) {
                "Import failed: ${t.message ?: "unknown error"}"
            } finally {
                tmp.delete()
            }
        }
        if (error != null) {
            _customModelError.value = error
            return
        }
        graph.customRepo.addImported(fileName)
        graph.modelRepo.rescan()
        showMessage(UiMessage("Imported $fileName"))
    }

    /** ggml/gguf model files start with a little-endian magic: "lmgg" (ggml), "tjgg" (ggjt) or "GGUF". */
    private fun isGgmlFile(f: java.io.File): Boolean = runCatching {
        val head = ByteArray(4)
        f.inputStream().use { if (it.read(head) != 4) return false }
        val magic = String(head, Charsets.US_ASCII)
        magic == "lmgg" || magic == "tjgg" || magic == "GGUF" || magic == "fmgg"
    }.getOrDefault(false)

    /**
     * Imports an AI Hub QNN zip: sniffs the arch, extracts the 4 payload
     * files into files/qnn/<arch>, and marks the matching catalog entry
     * downloaded. Wrong-arch packages are rejected with a clear message.
     */
    private suspend fun importQnnZip(uri: Uri, name: String) {
        val app = getApplication<Application>()
        withContext(Dispatchers.IO) {
            try {
                val stream = app.contentResolver.openInputStream(uri)
                    ?: run {
                        _customModelError.value = "Could not read the selected file"
                        return@withContext
                    }
                val sniffed = stream.use { com.anywhere.transcript.data.QnnImport.sniffArch(it) }
                    ?: com.anywhere.transcript.data.QnnImport.archFromSocKey(name)
                val deviceArch = com.anywhere.transcript.data.Hexagon.deviceArch()

                val arch = when {
                    sniffed != null -> sniffed
                    deviceArch != null -> deviceArch
                    else -> {
                        _customModelError.value = "Could not tell which chip this QNN package is for."
                        return@withContext
                    }
                }

                if (deviceArch != null && arch != deviceArch) {
                    _customModelError.value = "This package is for Hexagon $arch — this device is $deviceArch. " +
                        "Context binaries are chip-locked."
                    return@withContext
                }

                // extract (re-open: the sniff consumed the stream)
                app.contentResolver.openInputStream(uri)?.use { input ->
                    val written = com.anywhere.transcript.data.QnnImport.extract(
                        input,
                        com.anywhere.transcript.engine.QnnWhisperEngine.modelDir(app, arch),
                    ) ?: run {
                        _customModelError.value = "Could not read the QNN package zip."
                        return@use
                    }
                    if (written.containsAll(com.anywhere.transcript.data.QnnImport.REQUIRED)) {
                        graph.modelRepo.rescan()
                        _customModelError.value = null
                        showMessage(UiMessage("NPU package for Hexagon $arch imported"))
                    } else {
                        _customModelError.value = "Package incomplete — expected encoder/decoder .onnx + " +
                            "qairt context binaries (found: ${written.joinToString()})."
                    }
                }
            } catch (t: Throwable) {
                _customModelError.value = "QNN import failed: ${t.message ?: "unknown error"}"
            }
        }
    }

    fun removeCustomModel(modelId: String) {
        viewModelScope.launch {
            graph.modelRepo.delete(modelId)
            graph.customRepo.remove(modelId)
        }
    }

    // ---- history ----------------------------------------------------------------

    fun deleteHistory(entry: HistoryEntry) {
        viewModelScope.launch {
            graph.db.historyDao().deleteById(entry.id)
            showMessage(
                UiMessage("Transcript deleted", actionLabel = "Undo") {
                    viewModelScope.launch { graph.db.historyDao().insert(entry) }
                },
            )
        }
    }

    fun clearHistory() {
        viewModelScope.launch { graph.db.historyDao().clearAll() }
    }

    // ---- recording (live transcription) ---------------------------------------

    private val _recordState = MutableStateFlow(com.anywhere.transcript.transcription.RecordUiState())
    val recordState: StateFlow<com.anywhere.transcript.transcription.RecordUiState> = _recordState.asStateFlow()

    /** Bus job id of the last recording's final pass (Record tab shows only that job). */
    private val _takeJobId = MutableStateFlow<Long?>(null)
    val takeJobId: StateFlow<Long?> = _takeJobId.asStateFlow()

    /** One-shot navigation request from screens without a nav callback. */
    val goToModels = MutableStateFlow(false)

    private val recordSession by lazy {
        com.anywhere.transcript.transcription.LiveRecordingSession(
            getApplication(),
            viewModelScope,
            graph.settingsRepo,
            graph.modelRepo,
        ).also { session ->
            viewModelScope.launch { session.state.collect { _recordState.value = it } }
            session.onTakeFinished = { file ->
                // Run the final pass in-process (no FGS restart): stopping a
                // take can race a DONE-state service teardown, and
                // startForegroundService at that instant crashes with
                // ForegroundServiceDidNotStartInTimeException. The user is
                // in-app watching the Record tab; the bus state drives the UI.
                viewModelScope.launch(Dispatchers.IO) {
                    val id = graph.coordinator.start(
                        android.net.Uri.fromFile(file),
                        "Recording ${java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date())}",
                    )
                    _takeJobId.value = id
                    if (id == null) {
                        showMessage(UiMessage("Another transcription is running, so this take wasn't re-transcribed. The live text is still shown."))
                    }
                }
            }
        }
    }

    fun startRecording() {
        if (recordState.value.recording || recordState.value.preloading) return
        if (TranscriptionBus.isActive) {
            showMessage(UiMessage("Wait for the current transcription to finish before recording."))
            return
        }
        _takeJobId.value = null
        recordSession.reset()
        recordSession.start()
    }

    fun stopRecording() {
        recordSession.stop()
    }

    // ---- settings ---------------------------------------------------------------

    fun setTierOverride(v: String) = viewModelScope.launch { graph.settingsRepo.setTierOverride(v) }
    fun setBackendPref(v: String) = viewModelScope.launch { graph.settingsRepo.setBackendPref(v) }
    fun setLanguage(v: String) = viewModelScope.launch { graph.settingsRepo.setLanguage(v) }
    fun setTranslate(v: Boolean) = viewModelScope.launch { graph.settingsRepo.setTranslate(v) }
    fun setDynamicColor(v: Boolean) = viewModelScope.launch { graph.settingsRepo.setDynamicColor(v) }
    fun setThemeMode(v: String) = viewModelScope.launch { graph.settingsRepo.setThemeMode(v) }
    fun setHideIncompatibleModels(v: Boolean) = viewModelScope.launch { graph.settingsRepo.setHideIncompatibleModels(v) }
    fun setExportFormat(v: String) = viewModelScope.launch { graph.settingsRepo.setExportFormat(v) }

    /** Turns auto-export on for a folder picked with OpenDocumentTree (null = off). */
    fun setAutoExportFolder(tree: Uri?) {
        val resolver = getApplication<Application>().contentResolver
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        // drop the old grant so revoked folders don't pile up
        settings.value.autoExportUri?.let { old ->
            if (old != tree?.toString()) runCatching { resolver.releasePersistableUriPermission(Uri.parse(old), flags) }
        }
        if (tree != null) {
            val ok = runCatching { resolver.takePersistableUriPermission(tree, flags) }.isSuccess
            if (!ok) {
                showMessage(UiMessage("Couldn't get access to that folder. Try another one."))
                return
            }
        }
        viewModelScope.launch { graph.settingsRepo.setAutoExportUri(tree?.toString()) }
    }

    /** Writes [content] to a document created via the system Save dialog. */
    fun saveTranscript(uri: Uri, content: String) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                com.anywhere.transcript.data.TranscriptExporter.writeTo(getApplication(), uri, content)
            }
            val name = com.anywhere.transcript.ui.components.displayName(getApplication(), uri)
            showMessage(UiMessage(if (ok) "Saved ${name ?: "transcript"}" else "Couldn't save the file"))
        }
    }

    // ---- platform ---------------------------------------------------------------

    fun copyToClipboard(text: String) {
        val cm = getApplication<Application>().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Transcript", text))
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) {
            showMessage(UiMessage("Copied to clipboard"))
        }
    }

    fun shareText(text: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        getApplication<Application>().startActivity(
            Intent.createChooser(intent, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    private fun detectTier(): DeviceTier {
        val am = getApplication<Application>().getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return DeviceTier.detect(info.totalMem)
    }
}
