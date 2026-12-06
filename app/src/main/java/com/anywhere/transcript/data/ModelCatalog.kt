package com.anywhere.transcript.data

/**
 * Whisper ggml models hosted on Hugging Face (ggerganov/whisper.cpp).
 * Sizes are approximate (used for display and rough sanity checks only).
 * q8_0 is near-lossless.
 */
data class ModelInfo(
    val id: String,
    val file: String,
    val sizeBytes: Long,
    val tier: DeviceTier,
    val multilingual: Boolean,
    val params: String,
    val note: String? = null,
    /** Explicit download URL (custom models); null = default HF repo file. */
    val explicitUrl: String? = null,
    /** Hexagon arch this QNN context-binary package is compiled for (qnn packages only). */
    val qnnArch: String? = null,
    /** Human-readable SoC names this QNN package runs on, e.g. "Snapdragon 8 Elite". */
    val socLabel: String? = null,
    val labelOverride: String? = null,
) {
    val url: String get() = explicitUrl ?: "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/$file"

    val label: String = labelOverride ?: if (explicitUrl != null) {
        file.removeSuffix(".bin").removePrefix("ggml-").replaceFirstChar { it.uppercase() }
    } else buildString {
        // "tiny.en-q8_0" → "Tiny English · q8_0" (not "Tiny.en · q8_0 · EN")
        val base = id.substringBefore("-").removeSuffix(".en").replaceFirstChar { it.uppercase() }
        append(base)
        if (!multilingual) append(" English")
        if (id.contains("large-v3-turbo")) {
            clear()
            append("Large-v3 Turbo")
        } else if (id.contains("large-v3")) {
            clear()
            append("Large v3")
        }
        val quant = when {
            id.endsWith("-q8_0") || "-q8_0." in id -> "q8_0"
            id.endsWith("-q5_0") || "-q5_0." in id -> "q5_0"
            id.endsWith("-q5_1") || "-q5_1." in id -> "q5_1"
            else -> null
        }
        if (quant != null) append(" · ").append(quant)
    }
}

object ModelCatalog {
    private const val MB = 1024L * 1024

    val all: List<ModelInfo> = listOf(
        // ---- Low-end (4 GB) ----
        ModelInfo("tiny-q8_0", "ggml-tiny-q8_0.bin", 42 * MB, DeviceTier.LOW, true, "39M"),
        ModelInfo("tiny.en-q8_0", "ggml-tiny.en-q8_0.bin", 42 * MB, DeviceTier.LOW, false, "39M"),
        ModelInfo("base-q8_0", "ggml-base-q8_0.bin", 78 * MB, DeviceTier.LOW, true, "74M"),
        ModelInfo("base.en-q8_0", "ggml-base.en-q8_0.bin", 78 * MB, DeviceTier.LOW, false, "74M"),
        ModelInfo("base-q5_1", "ggml-base-q5_1.bin", 57 * MB, DeviceTier.LOW, true, "74M"),
        // ---- Mid-range (8 GB) ----
        ModelInfo("small-q8_0", "ggml-small-q8_0.bin", 256 * MB, DeviceTier.MID, true, "244M"),
        ModelInfo("small-q5_1", "ggml-small-q5_1.bin", 181 * MB, DeviceTier.MID, true, "244M"),
        ModelInfo("small.en-q8_0", "ggml-small.en-q8_0.bin", 256 * MB, DeviceTier.MID, false, "244M"),
        ModelInfo("medium-q5_0", "ggml-medium-q5_0.bin", 514 * MB, DeviceTier.MID, true, "769M", "Slower"),
        // ---- Flagship (16 GB) ----
        ModelInfo("large-v3-turbo-q8_0", "ggml-large-v3-turbo-q8_0.bin", 834 * MB, DeviceTier.FLAGSHIP, true, "809M"),
        ModelInfo("large-v3-turbo-q5_0", "ggml-large-v3-turbo-q5_0.bin", 547 * MB, DeviceTier.FLAGSHIP, true, "809M"),
        ModelInfo("large-v3-q5_0", "ggml-large-v3-q5_0.bin", 574 * MB, DeviceTier.FLAGSHIP, true, "1.5B", "Max accuracy · slower"),
        ModelInfo("medium-q8_0", "ggml-medium-q8_0.bin", 786 * MB, DeviceTier.FLAGSHIP, true, "769M", "Slower"),
        // ---- QNN NPU packages (Whisper-Large-V3-Turbo fp16, Qualcomm AI Hub) ----
        // Zips contain encoder/decoder ONNX + qairt context binaries; the app
        // extracts them to files/qnn for the QNN engine. Context binaries are
        // arch-locked: a v79 build only loads on a Hexagon v79 DSP, so the app
        // detects the chip and steers the user to the matching package.
        // Official listing: https://huggingface.co/qualcomm/Whisper-Large-V3-Turbo
        qnnModel("v69", "qualcomm_snapdragon_8gen1", "Snapdragon 8 Gen 1 / 8+ Gen 1", 1624630419L),
        qnnModel("v73", "qualcomm_qcs8550_proxy", "Snapdragon 8 Gen 2 / 8s Gen 3", 2018899790L),
        qnnModel("v75", "qualcomm_snapdragon_8gen3", "Snapdragon 8 Gen 3", 2018865656L),
        qnnModel("v79", "qualcomm_snapdragon_8_elite_for_galaxy", "Snapdragon 8 Elite", 2016549535L),
        qnnModel("v81", "qualcomm_snapdragon_8_elite_gen5_for_galaxy", "Snapdragon 8 Elite Gen 5", 2016742045L),
        // ---- Qwen3-ASR-0.6B (fp16) NPU packages, built for this app (see the HF repo's card) ----
        qwenModel("v69", "Snapdragon 8 Gen 1 / 8+ Gen 1"),
        qwenModel("v73", "Snapdragon 8 Gen 2 / 8s Gen 3"),
        qwenModel("v75", "Snapdragon 8 Gen 3"),
        qwenModel("v79", "Snapdragon 8 Elite"),
        qwenModel("v81", "Snapdragon 8 Elite Gen 5"),
    )

    const val QWEN_REPO = "https://huggingface.co/dan-el-7/qwen3-asr-0.6b-qnn/resolve/main"
    const val TRANSLATOR_REPO = "https://huggingface.co/dan-el-7/qwen3-1.7b-qnn/resolve/main"

    /** Hexagon archs whose translator package is published. */
    private val TRANSLATOR_ARCHS = setOf("v69", "v73", "v75", "v79", "v81")

    /**
     * Translator packages (Qwen3-1.7B fp16 on the NPU), one per Hexagon arch. Not speech models:
     * kept out of [all] so they're never picked for transcription.
     */
    val translators: List<ModelInfo> = listOf(
        "v69" to "Snapdragon 8 Gen 1 / 8+ Gen 1", "v73" to "Snapdragon 8 Gen 2 / 8s Gen 3",
        "v75" to "Snapdragon 8 Gen 3", "v79" to "Snapdragon 8 Elite", "v81" to "Snapdragon 8 Elite Gen 5",
    ).filter { it.first in TRANSLATOR_ARCHS }.map { (arch, soc) ->
        ModelInfo(
            id = "qwen3mt-$arch",
            file = "qwen3mt-$arch.zip",
            sizeBytes = 4_150L * MB,
            tier = DeviceTier.FLAGSHIP,
            multilingual = true,
            params = "1.7B",
            note = "NPU · translates to English",
            explicitUrl = "$TRANSLATOR_REPO/qwen3mt-$arch.zip",
            qnnArch = arch,
            socLabel = soc,
            labelOverride = "Translator",
        )
    }

    /** Translator package (runs on TranslatorEngine; never a speech model). */
    fun isTranslator(modelId: String): Boolean = modelId.startsWith("qwen3mt-")

    fun translatorFor(arch: String?): ModelInfo? = arch?.let { a -> translators.firstOrNull { it.qnnArch == a } }

    /** Qwen3-ASR-0.6B on the NPU: encoder + weight-shared decoder context binaries for one Hexagon arch. */
    private fun qwenModel(arch: String, socLabel: String): ModelInfo = ModelInfo(
        id = "qwen3asr-$arch",
        file = "qwen3asr-$arch.zip",
        sizeBytes = 1_850L * MB,
        tier = DeviceTier.FLAGSHIP,
        multilingual = true,
        params = "0.6B",
        note = "NPU · 30 languages",
        explicitUrl = "$QWEN_REPO/qwen3asr-$arch.zip",
        qnnArch = arch,
        socLabel = socLabel,
        labelOverride = "Qwen3-ASR",
    )

    /** Qualcomm AI Hub precompiled Whisper-Large-V3-Turbo (fp16) for a Hexagon arch. */
    private fun qnnModel(arch: String, socKey: String, socLabel: String, sizeBytes: Long): ModelInfo {
        val url = "https://qaihub-public-assets.s3.us-west-2.amazonaws.com/" +
            "qai-hub-models/models/whisper_large_v3_turbo/releases/v0.61.0/" +
            "whisper_large_v3_turbo-precompiled_qnn_onnx-float-${socKey}.zip"
        return ModelInfo(
            id = "qnn-turbo-$arch",
            file = "qnn-turbo-$arch.zip",
            sizeBytes = sizeBytes,
            tier = DeviceTier.FLAGSHIP,
            multilingual = true,
            params = "809M",
            note = "NPU · Turbo fp16",
            explicitUrl = url,
            qnnArch = arch,
            socLabel = socLabel,
            labelOverride = "Whisper Turbo",
        )
    }

    /** Whisper Turbo NPU packages (Qualcomm AI Hub). */
    val qnnModels: List<ModelInfo> = all.filter { it.id.startsWith("qnn-turbo-") }

    /** Qwen3-ASR NPU packages. */
    val qwenModels: List<ModelInfo> = all.filter { isQwenPackage(it.id) }

    val byId: Map<String, ModelInfo> = (all + translators).associateBy { it.id }

    /** Default model per device tier. */
    val recommended: Map<DeviceTier, String> = mapOf(
        DeviceTier.LOW to "base-q8_0",
        DeviceTier.MID to "small-q8_0",
        DeviceTier.FLAGSHIP to "large-v3-turbo-q8_0",
    )

    /** Whisper Turbo context-binary package (runs on QnnWhisperEngine). */
    fun isWhisperQnnPackage(modelId: String): Boolean = modelId.startsWith("qnn-turbo-")

    /** Qwen3-ASR context-binary package (runs on QwenAsrEngine). */
    fun isQwenPackage(modelId: String): Boolean = modelId.startsWith("qwen3asr-")

    /** Any NPU package (zip extracted per arch; never a whisper.cpp model). */
    fun isQnnPackage(modelId: String): Boolean = isWhisperQnnPackage(modelId) || isQwenPackage(modelId)

    /** Hexagon arch of an NPU package id ("qwen3asr-v79" → "v79"). */
    fun packageArch(modelId: String): String = modelId.substringAfterLast('-')

    /**
     * The model to use, in order: manual selection if downloaded → tier
     * recommendation if downloaded → any downloaded ggml model. Null only when
     * no ggml model is usable at all (QNN packages never run on the whisper.cpp
     * engine, so they don't count as a fallback here).
     */
    fun selectModel(
        settings: AppSettings,
        tier: DeviceTier,
        hexagonArch: String? = null,
        isDownloaded: (String) -> Boolean,
    ): ModelInfo? {
        settings.modelId?.takeIf { !isTranslator(it) }?.let { id ->
            byId[id]?.let { if (isDownloaded(it.id)) return it }
        }
        // Automatic: this chip's NPU package beats any CPU model when it's here
        // (it runs on the QNN engine, never as a whisper.cpp model)
        // Qwen3-ASR first: more accurate than Whisper Turbo at about the same NPU speed
        hexagonArch?.let { byId["qwen3asr-$it"] }?.let { if (isDownloaded(it.id)) return it }
        hexagonArch?.let { byId["qnn-turbo-$it"] }?.let { if (isDownloaded(it.id)) return it }
        recommendedFor(tier).let { if (isDownloaded(it.id)) return it }
        return all.firstOrNull { !isQnnPackage(it.id) && isDownloaded(it.id) }
    }

    fun recommendedFor(tier: DeviceTier): ModelInfo = byId.getValue(recommended.getValue(tier))

    fun forTier(tier: DeviceTier): List<ModelInfo> = all.filter { it.tier == tier }

    /**
     * Model choices offered at first launch, best first: the chip-matched NPU
     * Turbo package when the SoC has a supported Hexagon, then the tier
     * recommendation, then the lightest useful model.
     */
    fun onboardingOptions(tier: DeviceTier, hexagonArch: String?, npuConfirmed: Boolean = true): List<ModelInfo> {
        val options = mutableListOf<ModelInfo>()
        val npu = hexagonArch?.let { byId["qnn-turbo-$it"] }
        // the first option auto-downloads (~2 GB): only lead with the NPU
        // package on chips it was actually built for
        if (npu != null && npuConfirmed) options.add(npu)
        val tierPick = recommendedFor(tier)
        if (options.none { it.id == tierPick.id }) options.add(tierPick)
        if (npu != null && !npuConfirmed) options.add(npu)
        byId["small-q8_0"]?.let { if (options.none { o -> o.id == it.id }) options.add(it) }
        return options
    }
}
