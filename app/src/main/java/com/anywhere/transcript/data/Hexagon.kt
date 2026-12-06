package com.anywhere.transcript.data

import android.os.Build

/**
 * Maps the Android-reported SoC model to the Hexagon DSP architecture it carries.
 * QNN context binaries are arch-locked — a binary compiled for v79 only loads on
 * a v79 DSP — so downloads must match the chip, not the other way around.
 */
object Hexagon {

    /** SoC model as reported by Android (e.g. "SM8750"); API 31+, null when unknown. */
    fun socModel(): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL.takeIf { it.isNotBlank() } else null

    /**
     * Phone-class Qualcomm SoCs per Hexagon NPU generation, from Qualcomm's
     * QAIRT 2.52 "Supported Snapdragon devices" table (plus SM8845, whose
     * Dragonwing twin CQ8845 is listed as V81). Only generations we ship a
     * Whisper package for are listed; v66/v68 chips can't run fp16 context
     * binaries and newer ones (v85) have no package yet.
     *
     * [confirmed] = the chips each AI Hub package is compiled for. Others share
     * the NPU generation, but a context binary can still refuse them (less
     * VTCM, no FP16 on some mid-range parts), so the UI offers the package
     * without recommending or auto-downloading it.
     */
    private data class Soc(val model: String, val arch: String, val name: String, val confirmed: Boolean)

    private val SOCS = listOf(
        Soc("SM8450", "v69", "Snapdragon 8 Gen 1", true),
        Soc("SM8475", "v69", "Snapdragon 8+ Gen 1", true),
        Soc("SM7450", "v69", "Snapdragon 7 Gen 1", false),
        Soc("SM7475", "v69", "Snapdragon 7+ Gen 2", false),
        Soc("SM8550", "v73", "Snapdragon 8 Gen 2", true),
        Soc("QCS8550", "v73", "QCS8550", true),
        Soc("QCM8550", "v73", "QCM8550", true),
        Soc("SM8635", "v73", "Snapdragon 8s Gen 3", false),
        Soc("SM7675", "v73", "Snapdragon 7+ Gen 3", false),
        Soc("SM6450", "v73", "Snapdragon 6 Gen 1", false),
        Soc("QCS6690", "v73", "QCS6690", false),
        Soc("QCM6690", "v73", "QCM6690", false),
        Soc("SM8650", "v75", "Snapdragon 8 Gen 3", true),
        Soc("QCS8625", "v75", "QCS8625", false),
        Soc("SM8750", "v79", "Snapdragon 8 Elite", true),
        Soc("SM8850", "v81", "Snapdragon 8 Elite Gen 5", true),
        Soc("SM8845", "v81", "Snapdragon 8 Gen 5", false),
        Soc("CQ8845", "v81", "Dragonwing CQ8845", false),
    )

    // substring match: Galaxy-specific silicon carries suffixed model ids
    // (SM8750-AC, SM8750-3-NZAE, …) that must still map to the base chip
    private fun find(soc: String?): Soc? {
        val s = soc?.uppercase() ?: return null
        return SOCS.firstOrNull { it.model in s }
    }

    /** Hexagon arch for an SoC model string, or null for unknown / unsupported chips. */
    fun archForSoc(soc: String?): String? = find(soc)?.arch

    /** True when the NPU package for this chip's generation was built for this exact chip. */
    fun isConfirmedSoc(soc: String?): Boolean = find(soc)?.confirmed == true

    /** Marketing name for a known chip ("Snapdragon 8 Gen 5"), else null. */
    fun chipName(soc: String?): String? = find(soc)?.name

    /** This device's NPU package is the one built for this exact chip. */
    fun deviceConfirmed(): Boolean = isConfirmedSoc(socModel())

    /** This device's Hexagon arch, or null when the chip is unknown. */
    fun deviceArch(): String? = archForSoc(socModel())
}
