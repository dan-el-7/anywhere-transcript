package com.anywhere.transcript.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anywhere.transcript.R
import com.anywhere.transcript.data.Hexagon
import com.anywhere.transcript.engine.QnnWhisperEngine
import com.anywhere.transcript.ui.AppViewModel

/** What will run the next job, in words a user reads at a glance. */
data class EngineSummary(
    val title: String,
    val engine: String,
    val ready: Boolean,
    /** Large model on the CPU: worth a gentle hint towards a smaller one. */
    val slowHint: Boolean,
)

@Composable
fun rememberEngineSummary(vm: AppViewModel): EngineSummary {
    val ctx = LocalContext.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val tier by vm.effectiveTier.collectAsStateWithLifecycle()
    val modelStates by vm.modelStates.collectAsStateWithLifecycle()
    val selected = remember(settings.modelId, tier, modelStates) { vm.selectedModel() }
    val hexArch = remember { Hexagon.deviceArch() }
    val qnnReady = remember(modelStates) { hexArch != null && QnnWhisperEngine.modelsReady(ctx, hexArch) }
    // GPU only counts when the user opted in (OpenCL is off by default)
    val gpu = remember(settings.backendPref) {
        val optedIn = ctx.getSharedPreferences("engine_flags", android.content.Context.MODE_PRIVATE)
            .getBoolean("opencl_enabled", false)
        if (!optedIn) null else vm.backends.firstOrNull { it.isGpu }
    }

    val usesQwen = selected?.id?.let { com.anywhere.transcript.data.ModelCatalog.isQwenPackage(it) } == true
    val usesQnn = !usesQwen && (selected?.id?.startsWith("qnn-turbo") == true || settings.backendPref == "qnn")
    return when {
        usesQwen ->
            EngineSummary("Qwen3-ASR", "NPU · ${Hexagon.chipName(Hexagon.socModel()) ?: hexArch ?: "Snapdragon"}", true, false)
        usesQnn && hexArch != null && qnnReady ->
            EngineSummary("Whisper Turbo", "NPU · ${Hexagon.chipName(Hexagon.socModel()) ?: hexArch}", true, false)
        usesQnn && hexArch != null ->
            EngineSummary("Whisper Turbo", "NPU package not downloaded", false, false)
        selected == null -> EngineSummary("No model yet", "Download one to get started", false, false)
        else -> {
            val onGpu = settings.backendPref != "cpu" && gpu != null
            EngineSummary(
                title = selected.label,
                engine = if (onGpu) "GPU · ${gpu!!.name}" else "CPU",
                ready = true,
                slowHint = !onGpu && selected.sizeBytes > 400L * 1024 * 1024,
            )
        }
    }
}

/** Tappable model/engine row: "Large-v3 Turbo · q8_0 / CPU  >" as a one-item segmented list. */
@Composable
fun EngineRow(summary: EngineSummary, onClick: () -> Unit, modifier: Modifier = Modifier) {
    SegmentedListItem(
        onClick = onClick,
        shapes = ListItemDefaults.segmentedShapes(index = 0, count = 1),
        modifier = modifier.fillMaxWidth(),
        leadingContent = {
            IconBadge(
                R.drawable.ic_layers,
                size = 40.dp,
                container = if (summary.ready) MaterialTheme.colorScheme.secondaryContainer
                else MaterialTheme.colorScheme.errorContainer,
                content = if (summary.ready) MaterialTheme.colorScheme.onSecondaryContainer
                else MaterialTheme.colorScheme.onErrorContainer,
            )
        },
        supportingContent = {
            Text(summary.engine, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        trailingContent = {
            Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = "Change model")
        },
    ) {
        Text(summary.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** An icon centred in a tonal shape (circle by default, or one from MaterialShapes). */
@Composable
fun IconBadge(
    @DrawableRes icon: Int,
    size: Dp = 48.dp,
    container: Color = MaterialTheme.colorScheme.primaryContainer,
    content: Color = MaterialTheme.colorScheme.onPrimaryContainer,
    modifier: Modifier = Modifier,
    shape: Shape = CircleShape,
) {
    Box(
        modifier
            .size(size)
            .background(container, shape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = content, modifier = Modifier.size(size * 0.5f))
    }
}

/** M3 Expressive large flexible top app bar that collapses on scroll. */
@Composable
fun ExpressiveTopBar(
    title: String,
    scrollBehavior: TopAppBarScrollBehavior,
    subtitle: String? = null,
    navigationIcon: @Composable () -> Unit = {},
    actions: @Composable RowScope.() -> Unit = {},
) {
    LargeFlexibleTopAppBar(
        title = { Text(title) },
        subtitle = subtitle?.let { { Text(it) } },
        navigationIcon = navigationIcon,
        actions = actions,
        scrollBehavior = scrollBehavior,
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
        ),
    )
}

/** Shapes for item [index] of a [count]-long segmented list group. */
@Composable
fun segmented(index: Int, count: Int) = ListItemDefaults.segmentedShapes(index = index, count = count)

/** Small uppercase-free section label used across screens. */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(start = 4.dp, top = 6.dp),
    )
}

/** A label/value line for compact detail blocks. */
@Composable
fun MetaLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 24.dp),
        )
    }
}

/**
 * Header for a transcript that was translated: [title] on the left (with which version is
 * shown), the translate icon on the right to flip between the English translation and the
 * original-language transcript.
 */
@Composable
fun TranslatedHeader(
    title: String,
    showOriginal: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "$title · ${if (showOriginal) "original" else "English"}",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
        )
        androidx.compose.material3.IconToggleButton(checked = !showOriginal, onCheckedChange = { onToggle() }) {
            Icon(
                painterResource(com.anywhere.transcript.R.drawable.ic_translate),
                contentDescription = if (showOriginal) "Show English translation" else "Show original",
            )
        }
    }
}
