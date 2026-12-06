package com.anywhere.transcript.engine

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Checks the Kotlin BPE against ids from the Hugging Face tokenizer. Needs the translator
 * package's tokens.bin / merges.bin / qwen3mt.json: point QWEN_MT_SHARED at that folder
 * (skipped when it isn't set, e.g. in CI).
 */
class QwenBpeTest {

    @Test
    fun `matches the Hugging Face tokenizer`() {
        val dir = System.getenv("QWEN_MT_SHARED")?.let(::File)
        assumeTrue(dir != null && File(dir, "merges.bin").isFile)
        val bpe = QwenBpe(File(dir, "tokens.bin").readBytes(), File(dir, "merges.bin").readBytes())
        val cases = JSONObject(File(dir, "qwen3mt.json").readText()).getJSONArray("test_cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val want = c.getJSONArray("ids").let { a -> IntArray(a.length()) { a.getInt(it) } }
            assertArrayEquals(c.getString("text"), want, bpe.encode(c.getString("text")))
        }
    }
}
