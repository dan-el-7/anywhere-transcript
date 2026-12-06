package com.anywhere.transcript

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.core.content.IntentCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.anywhere.transcript.transcription.TranscriptionBus
import com.anywhere.transcript.ui.AppViewModel
import com.anywhere.transcript.ui.components.displayName
import com.anywhere.transcript.ui.screens.HistoryScreen
import com.anywhere.transcript.ui.screens.ModelsScreen
import com.anywhere.transcript.ui.screens.SettingsScreen
import com.anywhere.transcript.ui.screens.TranscribeScreen
import com.anywhere.transcript.ui.theme.AppTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {

    data class PendingShare(val files: List<Pair<Uri, String>>, val backendOverride: String? = null)

    private val pendingShare = MutableStateFlow<PendingShare?>(null)
    private val viewModel: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        // hold the splash until settings are read, so neither the Welcome
        // screen nor the wrong theme flashes on a cold start
        splash.setKeepOnScreenCondition { viewModel.needsOnboarding.value == null }
        enableEdgeToEdge()
        handleIntent(intent)
        setContent {
            val settings by viewModel.settings.collectAsStateWithLifecycle()
            AppTheme(settings) {
                AppRoot(viewModel, pendingShare)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        android.util.Log.i("ShareRoute", "handleIntent: action=${intent?.action}")
        val uris: List<Uri> = when (intent?.action) {
            Intent.ACTION_SEND ->
                listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE ->
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    .orEmpty()
                    .filterNotNull()
            else -> emptyList()
        }
        android.util.Log.i("ShareRoute", "handleIntent: ${uris.size} stream uri(s)")
        if (uris.isEmpty()) return
        val backendOverride = intent?.getStringExtra("debug_backend")

        // Copy immediately: share permissions on the source Uris can be transient.
        lifecycleScope.launch(Dispatchers.IO) {
            val dir = File(cacheDir, "inbox").apply { mkdirs() }
            runCatching {
                val dayAgo = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
                dir.listFiles()?.filter { it.lastModified() < dayAgo }?.forEach { it.delete() }
            }
            val copied = mutableListOf<Pair<Uri, String>>()
            uris.forEachIndexed { i, source ->
                val name = displayName(this@MainActivity, source) ?: "audio_${System.currentTimeMillis()}_$i"
                val safeName = name.replace(Regex("[^A-Za-z0-9._ ()-]"), "_")
                val dst = File(dir, "${System.currentTimeMillis()}_${i}_$safeName")
                val ok = runCatching {
                    contentResolver.openInputStream(source)?.use { input ->
                        dst.outputStream().use { input.copyTo(it) }
                    }
                    dst.length() > 0
                }.getOrDefault(false)
                if (ok) copied += Uri.fromFile(dst) to name else dst.delete()
            }

            if (copied.isNotEmpty()) {
                pendingShare.value = PendingShare(copied, backendOverride)
            } else if (!TranscriptionBus.isActive) {
                TranscriptionBus.update {
                    it.copy(
                        phase = com.anywhere.transcript.transcription.JobPhase.ERROR,
                        fileName = uris.firstOrNull()?.let { u -> displayName(this@MainActivity, u) } ?: "audio",
                        error = if (uris.size == 1) "Could not read the shared audio file." else "Could not read the shared audio files.",
                    )
                }
            }
        }
    }
}

@Composable
private fun AppRoot(vm: AppViewModel, pendingShare: MutableStateFlow<MainActivity.PendingShare?>) {
    val onboardingState by vm.needsOnboarding.collectAsStateWithLifecycle()
    val pending by pendingShare.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(Unit) {
        vm.messages.collect { msg ->
            snackbar.currentSnackbarData?.dismiss()
            val result = snackbar.showSnackbar(
                message = msg.text,
                actionLabel = msg.actionLabel,
                withDismissAction = msg.actionLabel == null,
                duration = SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed) msg.action?.invoke()
        }
    }

    // settings not loaded yet: the splash screen is still showing
    val onboarding = onboardingState ?: return

    var tab by rememberSaveable { mutableIntStateOf(0) }
    var showSettings by rememberSaveable { mutableStateOf(false) }

    // System back gesture: leave Settings first, then collapse to the home tab.
    BackHandler(enabled = showSettings) { showSettings = false }
    BackHandler(enabled = !showSettings && tab != 0) { tab = 0 }

    LaunchedEffect(pending, onboarding) {
        if (!onboarding) {
            pending?.let { p ->
                tab = 0
                vm.requestTranscribeAll(p.files, p.backendOverride)
                pendingShare.value = null
            }
        }
    }

    if (onboarding) {
        com.anywhere.transcript.ui.screens.OnboardingScreen(vm)
        return
    }

    // The pill floats over the screens (no opaque bottom-bar strip): lists
    // scroll underneath it and end with LocalPillPadding of extra space.
    Box(Modifier.fillMaxSize()) {
        // one-shot navigation from Record error card → Models tab
        val goToModels by vm.goToModels.collectAsStateWithLifecycle()
        LaunchedEffect(goToModels) {
            if (goToModels) {
                tab = 2
                vm.goToModels.value = false
            }
        }
        androidx.compose.runtime.CompositionLocalProvider(
            // the screens draw under the gesture bar, so their scroll end clears it
            // (plus the pill, when it's shown)
            com.anywhere.transcript.ui.components.LocalPillPadding provides
                androidx.compose.foundation.layout.WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() +
                (if (showSettings) 0.dp else com.anywhere.transcript.ui.components.PillNavBarHeight),
        ) {
            when {
                showSettings -> SettingsScreen(vm, onBack = { showSettings = false })
                tab == 0 -> TranscribeScreen(
                    vm = vm,
                    onGoToModels = { tab = 2 },
                    onOpenSettings = { showSettings = true },
                )
                tab == 1 -> com.anywhere.transcript.ui.screens.RecordScreen(vm)
                tab == 2 -> ModelsScreen(vm)
                else -> HistoryScreen(vm)
            }
        }
        if (!showSettings) {
            com.anywhere.transcript.ui.components.PillNavBar(
                tabs = listOf(
                    com.anywhere.transcript.ui.components.PillTab(R.drawable.ic_wave, "Transcribe"),
                    com.anywhere.transcript.ui.components.PillTab(R.drawable.ic_mic, "Record"),
                    com.anywhere.transcript.ui.components.PillTab(R.drawable.ic_layers, "Models"),
                    com.anywhere.transcript.ui.components.PillTab(R.drawable.ic_history, "History"),
                ),
                selected = tab,
                onSelect = { tab = it },
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
        SnackbarHost(
            snackbar,
            Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = if (showSettings) 0.dp else com.anywhere.transcript.ui.components.PillNavBarHeight),
        )
    }
}
