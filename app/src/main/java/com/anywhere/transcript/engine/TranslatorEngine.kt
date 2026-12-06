package com.anywhere.transcript.engine

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * Text → English translation with Qwen3-1.7B (fp16) on the Hexagon NPU, used after
 * transcription by every speech engine ("Translate to English").
 *
 * Package layout (one per Hexagon arch, in external files translator/<arch>/):
 *   p<i>_prefill.onnx, p<i>_decode.onnx   EPContext wrappers for part i (layers 7i..7i+7)
 *   p<i>.bin                              part i's weight-shared context binary
 *   embed_tokens.f16                      token embeddings (fp16, mmapped)
 *   tokens.bin, merges.bin                byte-level BPE tables (see [QwenBpe])
 *   qwen3mt.json                          sizes, parts, prompt ids
 * The decoder runs natively ([QwenNative]); there is no Java fallback.
 */
object TranslatorEngine {

    private const val TAG = "Translator"
    private const val PARTS = 4

    /** Oldest package revision that works (rev 1's RMSNorm overflowed fp16 and only produced EOS). */
    private const val MIN_REVISION = 2

    /** Longest piece of source text per call, in tokens; longer text is split at sentence ends. */
    private const val MAX_SOURCE_TOKENS = 200

    val FILES: List<String> = (0 until PARTS).flatMap { listOf("p${it}_prefill.onnx", "p${it}_decode.onnx", "p$it.bin") } +
        listOf("embed_tokens.f16", "tokens.bin", "merges.bin", "qwen3mt.json")

    private class Cfg(json: JSONObject) {
        val hidden = json.getInt("hidden")
        val ctx = json.getInt("ctx")
        val s = json.getInt("prefill_len")
        val kvHeads = json.getInt("kv_heads")
        val headDim = json.getInt("head_dim")
        val theta = json.getDouble("rope_theta")
        val partLayers = json.getJSONArray("parts").let { a -> IntArray(a.length()) { a.getJSONArray(it).let { r -> r.getInt(1) - r.getInt(0) } } }
        val prefix = json.getJSONArray("prefix_ids").let { a -> IntArray(a.length()) { a.getInt(it) } }
        val suffix = json.getJSONArray("suffix_ids").let { a -> IntArray(a.length()) { a.getInt(it) } }
        val eos = json.getJSONArray("eos_ids").let { a -> IntArray(a.length()) { a.getInt(it) } }
    }

    private var handle = 0L
    private var cfg: Cfg? = null
    private var embed: MappedByteBuffer? = null
    private var bpe: QwenBpe? = null
    private var tokOffsets = IntArray(0)
    private var tokBytes = ByteArray(0)

    fun modelDir(context: Context, arch: String): File = File(context.getExternalFilesDir(null), "translator/$arch")

    fun modelsReady(context: Context, arch: String): Boolean {
        val d = modelDir(context, arch)
        if (!FILES.all { File(d, it).let { f -> f.isFile && f.length() > 0 } }) return false
        // an outdated package counts as missing, so the Models tab offers the new one
        return runCatching { JSONObject(File(d, "qwen3mt.json").readText()).optInt("revision", 1) >= MIN_REVISION }.getOrDefault(false)
    }

    fun deleteExtracted(context: Context, arch: String) {
        modelDir(context, arch).deleteRecursively()
    }

    fun isInitialized(): Boolean = handle != 0L

    @Synchronized
    fun initIfNeeded(context: Context, arch: String): Boolean {
        if (handle != 0L) return true
        return try {
            val d = modelDir(context, arch)
            val c = Cfg(JSONObject(File(d, "qwen3mt.json").readText()))
            val (cos, sin) = QwenNative.rope(c.ctx, c.headDim, c.theta)
            val t0 = System.currentTimeMillis()
            val h = QwenNative.nativeInit(
                context.applicationInfo.nativeLibraryDir,
                Array(PARTS) { File(d, "p${it}_prefill.onnx").absolutePath },
                Array(PARTS) { File(d, "p${it}_decode.onnx").absolutePath },
                c.partLayers, c.kvHeads, c.headDim, c.ctx, c.s, c.hidden, cos, sin,
            )
            if (h == 0L) error("NPU sessions failed to start")
            embed = RandomAccessFile(File(d, "embed_tokens.f16"), "r").use { f ->
                f.channel.map(FileChannel.MapMode.READ_ONLY, 0, f.length())
            }.apply { order(ByteOrder.LITTLE_ENDIAN) }
            val tokens = File(d, "tokens.bin").readBytes()
            bpe = QwenBpe(tokens, File(d, "merges.bin").readBytes())
            ByteBuffer.wrap(tokens).order(ByteOrder.LITTLE_ENDIAN).let { b ->
                val n = b.int
                tokOffsets = IntArray(n + 1) { b.int }
                tokBytes = ByteArray(b.remaining()).also { b.get(it) }
            }
            cfg = c
            handle = h
            Log.i(TAG, "translator up in ${System.currentTimeMillis() - t0} ms")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "init failed", t)
            release()
            false
        }
    }

    @Synchronized
    fun release() {
        if (handle != 0L) QwenNative.nativeRelease(handle)
        handle = 0L
        cfg = null; embed = null; bpe = null
    }

    /**
     * English translation of [text] (any language). Long text is translated in sentence
     * groups. Returns "" for blank input; throws if the engine isn't loaded or a decode fails.
     */
    @Synchronized
    fun translate(text: String, isCancelled: () -> Boolean = { false }): String {
        val c = cfg ?: throw IllegalStateException("Translator isn't loaded")
        val b = bpe!!
        val src = text.trim()
        if (src.isEmpty()) return ""
        val out = StringBuilder()
        for (piece in chunks(src, b)) {
            if (isCancelled()) return ""
            if (out.isNotEmpty()) out.append(' ')
            out.append(translatePiece(piece, c, b, isCancelled))
        }
        return out.toString().trim()
    }

    private fun translatePiece(src: String, c: Cfg, b: QwenBpe, isCancelled: () -> Boolean): String {
        val ids = c.prefix + b.encode(src) + c.suffix
        val n = ids.size
        val slots = c.ctx - 1
        // room for the answer: translations run about as long as the source; leave headroom
        val maxNew = minOf(slots - n - 1, (n - c.prefix.size - c.suffix.size) * 2 + 32)
        require(maxNew > 8) { "text too long for the translator context ($n tokens)" }
        val rows = FloatArray((n - 1) * c.hidden)
        for (i in 0 until n - 1) embedRow(ids[i], c, rows, i * c.hidden)
        val last = FloatArray(c.hidden).also { embedRow(ids[n - 1], c, it, 0) }
        val t0 = System.currentTimeMillis()
        val gen = QwenNative.nativeGenerate(
            handle, rows, n - 1, last, embed!!, c.eos, maxNew,
            QwenNative.PartialListener { !isCancelled() },
        ) ?: if (isCancelled()) return "" else throw IllegalStateException("Translator decode failed")
        val result = detok(gen).trim()
        Log.i(TAG, "translated ${n} prompt tok → ${gen.size} tok in ${System.currentTimeMillis() - t0} ms")
        return result
    }

    /** Splits [text] into pieces of at most [MAX_SOURCE_TOKENS] tokens, at sentence ends where possible. */
    private fun chunks(text: String, b: QwenBpe): List<String> {
        if (b.encode(text).size <= MAX_SOURCE_TOKENS) return listOf(text)
        val sentences = SENTENCE_END.split(text).map { it.trim() }.filter { it.isNotEmpty() }
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var curTokens = 0
        for (s in sentences) {
            val t = b.encode(s).size
            if (cur.isNotEmpty() && curTokens + t > MAX_SOURCE_TOKENS) {
                out.add(cur.toString()); cur.clear(); curTokens = 0
            }
            if (t > MAX_SOURCE_TOKENS) {
                // a single huge "sentence" (no punctuation): cut by words
                s.split(' ').chunked(60).forEach { out.add(it.joinToString(" ")) }
                continue
            }
            if (cur.isNotEmpty()) cur.append(' ')
            cur.append(s); curTokens += t
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }

    // sentence ends in Latin, CJK and other scripts; keeps the punctuation with its sentence
    private val SENTENCE_END = Regex("(?<=[.!?。！？؟।…])\\s*")

    private fun embedRow(id: Int, c: Cfg, dst: FloatArray, at: Int) {
        val e = embed!!
        val base = id * c.hidden * 2
        for (i in 0 until c.hidden) dst[at + i] = halfToFloat(e.getShort(base + i * 2))
    }

    private fun detok(ids: IntArray): String {
        val out = java.io.ByteArrayOutputStream()
        for (id in ids) if (id in 0 until tokOffsets.size - 1) out.write(tokBytes, tokOffsets[id], tokOffsets[id + 1] - tokOffsets[id])
        return out.toString("UTF-8")
    }

    private fun halfToFloat(h: Short): Float {
        val bits = h.toInt() and 0xFFFF
        val sign = bits ushr 15
        val exp = (bits ushr 10) and 0x1F
        val mant = bits and 0x3FF
        val f = when (exp) {
            0 -> if (mant == 0) 0f else Math.scalb(mant.toFloat(), -24)
            31 -> if (mant == 0) Float.POSITIVE_INFINITY else Float.NaN
            else -> Float.fromBits(((exp - 15 + 127) shl 23) or (mant shl 13))
        }
        return if (sign == 1) -f else f
    }
}
