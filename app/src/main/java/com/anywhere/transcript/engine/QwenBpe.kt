package com.anywhere.transcript.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.util.regex.Pattern

/**
 * Qwen2/Qwen3 byte-level BPE encoder (the tokenizer.json of Qwen3 models), from two
 * pre-converted tables:
 *   tokens.bin  int32 n, int32 offsets[n+1], bytes  — token id → its UTF-8 bytes
 *   merges.bin  int32 n, then n × (a, b, merged)    — merges in rank order, as token ids
 * Text is NFC-normalized and split with Qwen's pre-tokenizer regex; each piece is BPE-merged
 * from single-byte tokens. Special tokens are never produced here: callers add their ids.
 */
class QwenBpe(tokens: ByteArray, merges: ByteArray) {

    private val byteToken = IntArray(256) { -1 }
    // (a, b) → rank << 32 | merged
    private val pairs = HashMap<Long, Long>(merges.size / 8)

    init {
        val t = ByteBuffer.wrap(tokens).order(ByteOrder.LITTLE_ENDIAN)
        val n = t.int
        val offs = IntArray(n + 1) { t.int }
        val base = t.position()
        for (id in 0 until n) {
            if (offs[id + 1] - offs[id] == 1) {
                val b = tokens[base + offs[id]].toInt() and 0xFF
                if (byteToken[b] < 0) byteToken[b] = id
            }
        }
        val m = ByteBuffer.wrap(merges).order(ByteOrder.LITTLE_ENDIAN)
        val count = m.int
        for (rank in 0 until count) {
            val a = m.int; val b = m.int; val merged = m.int
            pairs.putIfAbsent(key(a, b), (rank.toLong() shl 32) or (merged.toLong() and 0xFFFFFFFFL))
        }
    }

    private fun key(a: Int, b: Int) = (a.toLong() shl 32) or (b.toLong() and 0xFFFFFFFFL)

    fun encode(text: String): IntArray {
        val out = ArrayList<Int>()
        val m = PRETOKEN.matcher(Normalizer.normalize(text, Normalizer.Form.NFC))
        while (m.find()) bpe(m.group().toByteArray(Charsets.UTF_8), out)
        return out.toIntArray()
    }

    private fun bpe(bytes: ByteArray, out: MutableList<Int>) {
        val ids = ArrayList<Int>(bytes.size)
        for (b in bytes) ids.add(byteToken[b.toInt() and 0xFF])
        while (ids.size > 1) {
            var best = Long.MAX_VALUE
            var at = -1
            for (i in 0 until ids.size - 1) {
                val v = pairs[key(ids[i], ids[i + 1])] ?: continue
                if (v < best) { best = v; at = i }
            }
            if (at < 0) break
            val a = ids[at]; val b = ids[at + 1]
            val merged = (best and 0xFFFFFFFFL).toInt()
            // merge every occurrence of this pair, left to right
            var i = at
            while (i < ids.size - 1) {
                if (ids[i] == a && ids[i + 1] == b) { ids[i] = merged; ids.removeAt(i + 1) }
                i++
            }
        }
        out.addAll(ids)
    }

    companion object {
        // Qwen2 pre-tokenizer (tokenizer.json "Split" pattern); \s etc. must be Unicode-aware like the Rust regex
        private const val SPLIT =
            "(?i:'s|'t|'re|'ve|'m|'ll|'d)|[^\\r\\n\\p{L}\\p{N}]?\\p{L}+|\\p{N}| ?[^\\s\\p{L}\\p{N}]+[\\r\\n]*|\\s*[\\r\\n]+|\\s+(?!\\S)|\\s+"

        // Android's regex (ICU) is Unicode-aware already and rejects UNICODE_CHARACTER_CLASS;
        // the desktop JVM (unit tests) needs the flag for \s to match Unicode spaces.
        private val PRETOKEN: Pattern =
            runCatching { Pattern.compile(SPLIT, Pattern.UNICODE_CHARACTER_CLASS) }.getOrElse { Pattern.compile(SPLIT) }
    }
}
