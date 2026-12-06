package com.anywhere.transcript.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCatalogTest {

    @Test
    fun `ids are unique and files are ggml bins or qnn packages`() {
        val ids = ModelCatalog.all.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        ModelCatalog.all.forEach { m ->
            if (ModelCatalog.isQwenPackage(m.id)) {
                assertTrue(m.file.endsWith(".zip"))
                assertTrue(m.url.startsWith("https://huggingface.co/dan-el-7/qwen3-asr-0.6b-qnn/resolve/main/"))
                assertTrue(m.url.endsWith(m.file))
            } else if (ModelCatalog.isQnnPackage(m.id)) {
                assertTrue(m.file.endsWith(".zip"))
                assertTrue(m.url.startsWith("https://qaihub-public-assets.s3.us-west-2.amazonaws.com/"))
                assertTrue(m.url.endsWith(".zip"))
            } else {
                assertTrue(m.file.startsWith("ggml-") && m.file.endsWith(".bin"))
                assertTrue(m.url.startsWith("https://huggingface.co/ggerganov/whisper.cpp/resolve/main/"))
                assertTrue(m.url.endsWith(m.file))
            }
            assertTrue(m.sizeBytes > 0)
        }
    }

    @Test
    fun `every tier has a recommendation that belongs to it`() {
        DeviceTier.entries.forEach { tier ->
            val recId = ModelCatalog.recommended.getValue(tier)
            val rec = ModelCatalog.byId[recId]
            assertTrue("recommended $recId must exist", rec != null)
            assertEquals(tier, rec?.tier)
        }
    }

    @Test
    fun `english-only models are not multilingual`() {
        ModelCatalog.all.forEach { m ->
            if (m.id.endsWith(".en-q8_0") || m.id.endsWith(".en-q5_1") || m.id.endsWith(".en-q5_0")) {
                assertFalse(m.multilingual)
            }
        }
        // q8_0 is near-lossless: the per-tier recommendations use it
        DeviceTier.entries.forEach { tier ->
            assertTrue(ModelCatalog.recommendedFor(tier).id.endsWith("-q8_0"))
        }
    }

    @Test
    fun `catalog models derive HF urls`() {
        val base = ModelCatalog.byId.getValue("base-q8_0")
        assertEquals("https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q8_0.bin", base.url)
    }

    @Test
    fun `custom models keep explicit urls`() {
        val custom = ModelInfo(
            id = "custom-x",
            file = "ggml-my-model.bin",
            sizeBytes = 1,
            tier = DeviceTier.FLAGSHIP,
            multilingual = true,
            params = "custom",
            explicitUrl = "https://example.com/models/ggml-my-model.bin",
        )
        assertEquals("https://example.com/models/ggml-my-model.bin", custom.url)
        // default derivation still applies when no explicit url is set
        val derived = custom.copy(explicitUrl = null)
        assertEquals("https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-my-model.bin", derived.url)
    }

    @Test
    fun `tier grouping is complete and sane`() {
        ModelCatalog.forTier(DeviceTier.LOW).forEach { assertTrue(it.sizeBytes < 200L * 1024 * 1024) }
        ModelCatalog.forTier(DeviceTier.MID).forEach { assertTrue(it.sizeBytes < 600L * 1024 * 1024) }
        ModelCatalog.forTier(DeviceTier.FLAGSHIP).isNotEmpty()
    }

    @Test
    fun `qnn packages use the correct AI Hub S3 key format`() {
        ModelCatalog.qnnModels.forEach { m ->
            assertTrue(m.qnnArch != null)
            assertTrue(m.socLabel != null)
            // keys are underscore-separated after "-float-"; dashes there = 403 from S3
            val key = m.url.substringAfter("-float-")
            assertFalse("S3 key must not contain dashes: ${m.url}", key.contains('-'))
            assertTrue(m.url.startsWith("https://qaihub-public-assets.s3.us-west-2.amazonaws.com/"))
        }
    }

    @Test
    fun `soc models map to hexagon archs`() {
        assertEquals("v69", Hexagon.archForSoc("SM8450"))
        assertEquals("v69", Hexagon.archForSoc("SM8475"))
        assertEquals("v73", Hexagon.archForSoc("SM8550"))
        assertEquals("v73", Hexagon.archForSoc("SM8635"))
        assertEquals("v75", Hexagon.archForSoc("SM8650"))
        assertEquals("v79", Hexagon.archForSoc("SM8750"))
        assertEquals("v81", Hexagon.archForSoc("SM8850"))
        assertEquals(null, Hexagon.archForSoc("SM9999"))
        assertEquals(null, Hexagon.archForSoc(null))
    }

    @Test
    fun `chips sharing an npu generation map to its package`() {
        assertEquals("v69", Hexagon.archForSoc("SM7450"))  // 7 Gen 1
        assertEquals("v69", Hexagon.archForSoc("SM7475"))  // 7+ Gen 2
        assertEquals("v73", Hexagon.archForSoc("SM6450"))  // 6 Gen 1
        assertEquals("v73", Hexagon.archForSoc("SM7675"))  // 7+ Gen 3
        assertEquals("v75", Hexagon.archForSoc("QCS8625"))
        assertEquals(null, Hexagon.archForSoc("SM8350"))   // 888: v68, no fp16 package
        assertEquals(null, Hexagon.archForSoc("SM8950"))   // v85: no package yet
    }

    @Test
    fun `only package target chips are confirmed`() {
        assertTrue(Hexagon.isConfirmedSoc("SM8750-AC"))
        assertTrue(Hexagon.isConfirmedSoc("SM8850"))
        assertTrue(!Hexagon.isConfirmedSoc("SM8845"))
        assertTrue(!Hexagon.isConfirmedSoc("SM7450"))
        assertTrue(!Hexagon.isConfirmedSoc(null))
    }

    @Test
    fun `unconfirmed chips get the npu package offered but not first`() {
        val opts = ModelCatalog.onboardingOptions(DeviceTier.FLAGSHIP, "v81", npuConfirmed = false)
        assertTrue(opts.first().id != "qnn-turbo-v81")
        assertTrue(opts.any { it.id == "qnn-turbo-v81" })
        val confirmed = ModelCatalog.onboardingOptions(DeviceTier.FLAGSHIP, "v81", npuConfirmed = true)
        assertEquals("qnn-turbo-v81", confirmed.first().id)
    }

    @Test
    fun `suffixed galaxy soc variants map to the base arch`() {
        assertEquals("v79", Hexagon.archForSoc("SM8750-AC"))
        assertEquals("v79", Hexagon.archForSoc("SM8750-3-NZAE"))
        assertEquals("v81", Hexagon.archForSoc("SM8850-AC"))
        // Snapdragon 8 Gen 5 (OnePlus 15R, iQOO 15R, …) shares the v81 NPU
        assertEquals("v81", Hexagon.archForSoc("SM8845"))
        assertEquals("v73", Hexagon.archForSoc("QCS8550"))
    }

    @Test
    fun `onboarding options lead with the NPU package on Hexagon devices`() {
        val withNpu = ModelCatalog.onboardingOptions(DeviceTier.FLAGSHIP, "v79")
        assertEquals("qnn-turbo-v79", withNpu.first().id)
        assertTrue(withNpu.size >= 2)
        // no duplication between tiers and options
        assertEquals(withNpu.size, withNpu.map { it.id }.toSet().size)

        val noNpu = ModelCatalog.onboardingOptions(DeviceTier.MID, null)
        assertEquals(ModelCatalog.recommendedFor(DeviceTier.MID).id, noNpu.first().id)
    }

    @Test
    fun `selectModel prefers a downloaded manual selection`() {
        val s = AppSettings(modelId = "small-q8_0")
        val picked = ModelCatalog.selectModel(s, DeviceTier.MID) { it == "small-q8_0" || it == "base-q8_0" }
        assertEquals("small-q8_0", picked?.id)
    }

    @Test
    fun `selectModel ignores a manual selection that is not downloaded`() {
        val s = AppSettings(modelId = "large-v3-turbo-q8_0")
        val picked = ModelCatalog.selectModel(s, DeviceTier.MID) { it == "small-q8_0" }
        // falls back to the tier recommendation, NOT the undownloaded pick
        assertEquals("small-q8_0", picked?.id)
    }

    @Test
    fun `selectModel falls back to any downloaded ggml model when recommendation is missing`() {
        val s = AppSettings(modelId = null)
        val picked = ModelCatalog.selectModel(s, DeviceTier.MID) { it == "tiny.en-q8_0" }
        assertEquals("tiny.en-q8_0", picked?.id)
    }

    @Test
    fun `selectModel never falls back to a QNN package`() {
        val s = AppSettings(modelId = null)
        val picked = ModelCatalog.selectModel(s, DeviceTier.FLAGSHIP) { ModelCatalog.isQnnPackage(it) }
        assertEquals(null, picked)
    }

    @Test
    fun `selectModel returns null when nothing is downloaded`() {
        val s = AppSettings(modelId = "small-q8_0")
        val picked = ModelCatalog.selectModel(s, DeviceTier.MID) { false }
        assertEquals(null, picked)
    }

    @Test
    fun `automatic pick prefers this chip's NPU package over the CPU tier model`() {
        val s = AppSettings(modelId = null)
        val have = setOf("large-v3-turbo-q8_0", "qnn-turbo-v79")
        assertEquals("qnn-turbo-v79", ModelCatalog.selectModel(s, DeviceTier.FLAGSHIP, "v79") { it in have }?.id)
        // a package for another chip never wins
        assertEquals("large-v3-turbo-q8_0", ModelCatalog.selectModel(s, DeviceTier.FLAGSHIP, "v75") { it in have }?.id)
        // a manual CPU pick still wins
        val manual = AppSettings(modelId = "large-v3-turbo-q8_0")
        assertEquals("large-v3-turbo-q8_0", ModelCatalog.selectModel(manual, DeviceTier.FLAGSHIP, "v79") { it in have }?.id)
    }
}
