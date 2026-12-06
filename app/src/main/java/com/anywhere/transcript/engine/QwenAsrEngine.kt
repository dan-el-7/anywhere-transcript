package com.anywhere.transcript.engine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * Qwen3-ASR-0.6B (fp16) on the Hexagon NPU: an audio encoder plus a Qwen3
 * decoder, both as QNN context binaries run through ONNX Runtime's QNN EP.
 *
 * Package layout (one per Hexagon arch, in external files qwen/<arch>/):
 *   encoder.onnx + encoder.bin       one 8 s window: mel (1,128,800) → (1,104,1024)
 *   prefill.onnx, decode.onnx        EPContext wrappers for the two graphs of
 *   decoder.bin                      one weight-shared context binary
 *   embed_tokens.f16                 token embeddings (fp16, mmapped)
 *   tokens.bin                       id → UTF-8 bytes
 *   qwen3asr.json                    prompt ids, sizes, language prompts
 *
 * Decoder contract (static shapes, CTX = 512 KV slots): prefill takes 128
 * new tokens over 384 past slots and returns their K/V; decode takes one
 * token over 511 past slots and returns the argmax token + its K/V. The
 * host owns the cache, positions (RoPE cos/sin) and masks.
 *
 * Prefill + decode normally run natively (qwen_htp.cpp): the KV cache sits in
 * QNN shared memory, bound once, so a step doesn't copy ~117 MB of cache into
 * the NPU. If that can't start, the Java sessions below do the same work.
 */
object QwenAsrEngine {

    init {
        System.loadLibrary("whisper_htp")
    }

    /** Gets the generated ids so far; returning false cancels the decode. */
    fun interface PartialListener {
        fun onPartial(ids: IntArray): Boolean
    }

    private external fun nativeInit(
        libDir: String, prefillPath: String, decodePath: String,
        layers: Int, kvHeads: Int, headDim: Int, ctx: Int, s: Int, hidden: Int,
        cos: FloatArray, sin: FloatArray,
    ): Long

    private external fun nativeGenerate(
        handle: Long, rows: FloatArray, n: Int, last: FloatArray,
        embed: ByteBuffer, eos: IntArray, listener: PartialListener?,
    ): IntArray?

    private external fun nativeRelease(handle: Long)

    private var nativeHandle = 0L

    private const val TAG = "QwenAsr"
    private const val NEG = -1e4f

    /** Audio per decoder pass: 3 encoder windows (312 audio tokens) fit the 512-slot context. */
    const val WINDOW_SEC = 24

    val FILES = listOf(
        "encoder.onnx", "encoder.bin", "prefill.onnx", "decode.onnx", "decoder.bin",
        "embed_tokens.f16", "tokens.bin", "qwen3asr.json",
    )

    private class Cfg(json: JSONObject) {
        val hidden = json.getInt("hidden")
        val ctx = json.getInt("ctx")
        val s = json.getInt("prefill_len")
        val layers = json.getInt("layers")
        val kvHeads = json.getInt("kv_heads")
        val headDim = json.getInt("head_dim")
        val theta = json.getDouble("rope_theta")
        val winFrames = json.getInt("window_frames")
        val winTokens = json.getInt("window_tokens")
        val chunkFrames = json.getInt("chunk_frames")
        val chunkTokens = json.getInt("chunk_tokens")
        val prefix = json.getJSONArray("prefix_ids").ints()
        val systemEnd = json.getJSONArray("system_end_ids").ints()
        val suffix = json.getJSONArray("suffix_ids").ints()
        val asrText = json.getInt("asr_text_id")
        val eos = json.getJSONArray("eos_ids").ints().toSet()
        val langs: Map<String, IntArray> = json.getJSONObject("languages").let { o ->
            o.keys().asSequence().associateWith { o.getJSONObject(it).getJSONArray("force_ids").ints() }
        }
    }

    private fun org.json.JSONArray.ints() = IntArray(length()) { getInt(it) }

    private var env: OrtEnvironment? = null
    private var encoder: OrtSession? = null
    private var prefill: OrtSession? = null
    private var decode: OrtSession? = null
    private var cfg: Cfg? = null
    private var embed: MappedByteBuffer? = null
    private var tokOffsets: IntArray = IntArray(0)
    private var tokBytes: ByteArray = ByteArray(0)
    private var cos: FloatArray = FloatArray(0)
    private var sin: FloatArray = FloatArray(0)
    private var prefillInputs: Set<String> = emptySet()

    // KV cache: per layer K and V, (1, kvHeads, CTX-1, headDim), native memory so
    // the decode graph reads it without a copy. Prefill reads the first CTX-S
    // slots through a separate packed copy.
    private var kv: Array<FloatBuffer> = emptyArray()
    private var kvPast: Array<FloatBuffer> = emptyArray()

    fun modelDir(context: Context, arch: String): File =
        File(context.getExternalFilesDir(null), "qwen/$arch")

    fun modelsReady(context: Context, arch: String): Boolean {
        val d = modelDir(context, arch)
        return FILES.all { File(d, it).let { f -> f.isFile && f.length() > 0 } }
    }

    fun deleteExtracted(context: Context, arch: String) {
        modelDir(context, arch).deleteRecursively()
    }

    fun isInitialized(): Boolean = encoder != null && (nativeHandle != 0L || decode != null)

    private fun options(context: Context): OrtSession.SessionOptions =
        OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
            // high_performance, not burst: burst overheats passively cooled devices (see htp_whisper.cpp)
            addQnn(
                mapOf(
                    "backend_path" to "${context.applicationInfo.nativeLibraryDir}/libQnnHtp.so",
                    "htp_performance_mode" to "high_performance",
                ),
            )
            // prefill + decode are two graphs of ONE context binary: load it once
            addConfigEntry("ep.share_ep_contexts", "1")
            // a graph that can't run on the NPU must fail, not crawl on the CPU
            addConfigEntry("session.disable_cpu_ep_fallback", "1")
        }

    /** Opens the three sessions. Synchronized: Record preload and a file job can race here. */
    @Synchronized
    fun initIfNeeded(context: Context, arch: String): Boolean {
        if (isInitialized()) return true
        return try {
            val d = modelDir(context, arch)
            val c = Cfg(JSONObject(File(d, "qwen3asr.json").readText()))
            val e = OrtEnvironment.getEnvironment()
            val t0 = System.currentTimeMillis()
            encoder = e.createSession(File(d, "encoder.onnx").absolutePath, options(context))

            embed = RandomAccessFile(File(d, "embed_tokens.f16"), "r").use { f ->
                f.channel.map(FileChannel.MapMode.READ_ONLY, 0, f.length())
            }.apply { order(ByteOrder.LITTLE_ENDIAN) }
            loadTokens(File(d, "tokens.bin"))

            // RoPE tables for every position the context can hold
            val half = c.headDim / 2
            cos = FloatArray(c.ctx * c.headDim)
            sin = FloatArray(c.ctx * c.headDim)
            for (p in 0 until c.ctx) for (i in 0 until half) {
                val a = p / Math.pow(c.theta, 2.0 * i / c.headDim)
                val cv = Math.cos(a).toFloat()
                val sv = Math.sin(a).toFloat()
                cos[p * c.headDim + i] = cv; cos[p * c.headDim + i + half] = cv
                sin[p * c.headDim + i] = sv; sin[p * c.headDim + i + half] = sv
            }
            nativeHandle = runCatching {
                nativeInit(
                    context.applicationInfo.nativeLibraryDir,
                    File(d, "prefill.onnx").absolutePath, File(d, "decode.onnx").absolutePath,
                    c.layers, c.kvHeads, c.headDim, c.ctx, c.s, c.hidden, cos, sin,
                )
            }.onFailure { Log.e(TAG, "native decoder unavailable", it) }.getOrDefault(0L)
            if (nativeHandle == 0L) {
                Log.w(TAG, "falling back to the Java decoder (copies the KV cache every step)")
                prefill = e.createSession(File(d, "prefill.onnx").absolutePath, options(context))
                decode = e.createSession(File(d, "decode.onnx").absolutePath, options(context))
                prefillInputs = prefill!!.inputNames
                val slots = c.ctx - 1
                kv = Array(2 * c.layers) { directFloats(c.kvHeads * slots * c.headDim) }
                kvPast = Array(2 * c.layers) { directFloats(c.kvHeads * (c.ctx - c.s) * c.headDim) }
            }
            Log.i(TAG, "sessions up in ${System.currentTimeMillis() - t0} ms (${if (nativeHandle != 0L) "native" else "java"} decoder)")
            cfg = c
            env = e
            if (!HtpWhisper.nativeMelInit(melFilters(context).absolutePath, 128)) error("mel init failed")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "init failed", t)
            release()
            false
        }
    }

    private fun melFilters(context: Context): File {
        val f = File(File(context.filesDir, "qnn-assets").apply { mkdirs() }, "mel_filters_128.bin")
        if (!f.exists()) context.assets.open("mel_filters_128.bin").use { i -> f.outputStream().use { i.copyTo(it) } }
        return f
    }

    private fun loadTokens(f: File) {
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        val n = b.int
        tokOffsets = IntArray(n + 1) { b.int }
        tokBytes = ByteArray(b.remaining()).also { b.get(it) }
    }

    private fun directFloats(n: Int): FloatBuffer =
        ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    @Synchronized
    fun release() {
        listOf(decode, prefill, encoder).forEach { runCatching { it?.close() } }
        if (nativeHandle != 0L) { nativeRelease(nativeHandle); nativeHandle = 0L }
        decode = null; prefill = null; encoder = null
        cfg = null; embed = null
        kv = emptyArray(); kvPast = emptyArray()
    }

    /** UTF-8 text of [ids], dropping special tokens (they map to no bytes). */
    private fun detok(ids: List<Int>): String {
        val out = java.io.ByteArrayOutputStream()
        for (id in ids) if (id in 0 until tokOffsets.size - 1) {
            out.write(tokBytes, tokOffsets[id], tokOffsets[id + 1] - tokOffsets[id])
        }
        return out.toString("UTF-8")
    }

    /** Model output = optional "language X<asr_text>" then the transcript. */
    private fun transcriptOf(ids: List<Int>, asrText: Int): String {
        val i = ids.indexOf(asrText)
        return detok(if (i >= 0) ids.subList(i + 1, ids.size) else ids).trim()
    }

    /**
     * Transcribes up to [WINDOW_SEC] of 16 kHz mono PCM. [languageIso] "auto"
     * lets the model detect the language; a supported code forces it.
     * Throws on engine failure (a silent "" looked like an empty recording).
     */
    @Synchronized
    fun transcribeWindow(
        pcm: FloatArray,
        languageIso: String,
        onPartialText: (String) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): String {
        val c = cfg ?: throw IllegalStateException("Qwen NPU engine isn't loaded")
        val e = env!!
        val samples = minOf(pcm.size, WINDOW_SEC * 16000)
        if (samples < 1600) return "" // under 0.1 s: nothing to hear
        val t0 = System.currentTimeMillis()

        // ---- audio → encoder embeddings ----
        val mel = HtpWhisper.nativeMel(if (pcm.size == samples) pcm else pcm.copyOf(samples), fp16Out = true)
            ?: throw IllegalStateException("NPU audio preprocessing failed")
        val melFrames = mel.size / 128 // 3000 (30 s layout)
        val valid = samples / 160
        val windows = (valid + c.winFrames - 1) / c.winFrames
        val audio = ArrayList<FloatArray>(windows * c.winTokens)
        for (w in 0 until windows) {
            if (isCancelled()) return ""
            val x = FloatArray(128 * c.winFrames)
            for (m in 0 until 128) for (t in 0 until c.winFrames) {
                val f = w * c.winFrames + t
                // frames past the audio are 0.0 (the model's padding value), not mel silence
                x[m * c.winFrames + t] = if (f < valid && f < melFrames) halfToFloat(mel[m * melFrames + f]) else 0f
            }
            val bias = FloatArray(c.winTokens) { NEG }
            val keep = BooleanArray(c.winTokens)
            for (ch in 0 until c.winFrames / c.chunkFrames) {
                val frames = (valid - (w * c.winFrames + ch * c.chunkFrames)).coerceIn(0, c.chunkFrames)
                var n = frames
                repeat(3) { n = if (n > 0) (n - 1) / 2 + 1 else 0 } // three stride-2 convs
                for (j in 0 until n) { bias[ch * c.chunkTokens + j] = 0f; keep[ch * c.chunkTokens + j] = true }
            }
            OnnxTensor.createTensor(e, FloatBuffer.wrap(x), longArrayOf(1, 128, c.winFrames.toLong())).use { melT ->
                OnnxTensor.createTensor(e, FloatBuffer.wrap(bias), longArrayOf(1, c.winTokens.toLong())).use { biasT ->
                    encoder!!.run(mapOf("mel" to melT, "key_bias" to biasT)).use { r ->
                        val out = (r.get(0) as OnnxTensor).floatBuffer
                        for (j in 0 until c.winTokens) if (keep[j]) {
                            val row = FloatArray(c.hidden)
                            out.position(j * c.hidden); out.get(row)
                            audio.add(row)
                        }
                    }
                }
            }
        }
        val tEnc = System.currentTimeMillis()

        // ---- prompt embeddings ----
        val forced = languageIso.lowercase().let { if (it == "nb") "no" else it }.let { c.langs[it] }
        val promptIds = ArrayList<Int>()
        val rows = ArrayList<FloatArray>()
        fun addIds(ids: IntArray) = ids.forEach { promptIds.add(it); rows.add(embedRow(it, c)) }
        addIds(c.prefix)
        addIds(c.systemEnd)
        audio.forEach { promptIds.add(-1); rows.add(it) }
        addIds(c.suffix)
        forced?.let { addIds(it) }
        val n = rows.size
        val slots = c.ctx - 1
        require(n < slots - 8) { "audio window too long for the decoder context ($n tokens)" }

        if (nativeHandle != 0L) {
            val flat = FloatArray((n - 1) * c.hidden)
            for (i in 0 until n - 1) System.arraycopy(rows[i], 0, flat, i * c.hidden, c.hidden)
            val lead = forced?.toList() ?: emptyList()
            var lastPartial = ""
            val ids = nativeGenerate(nativeHandle, flat, n - 1, rows[n - 1], embed!!, c.eos.toIntArray(), PartialListener { part ->
                if (isCancelled()) return@PartialListener false
                transcriptOf(lead + part.toList(), c.asrText).takeIf { it.isNotEmpty() && it != lastPartial }?.let {
                    lastPartial = it
                    onPartialText(it)
                }
                true
            })
            if (ids == null) {
                if (isCancelled()) return ""
                throw IllegalStateException("Qwen NPU decode failed")
            }
            val all = lead + ids.toList()
            val text = transcriptOf(all, c.asrText)
            Log.i(
                TAG,
                "window ${samples / 16000f}s: enc ${tEnc - t0} ms, decoder ${System.currentTimeMillis() - tEnc} ms " +
                    "($n prompt tok, ${ids.size} new), lang=${detok(all.takeWhile { it != c.asrText })}",
            )
            return text
        }

        // ---- prefill all but the last prompt token ----
        val p = c.ctx - c.s
        kv.forEach { b -> b.clear(); while (b.hasRemaining()) b.put(0f); b.clear() }
        var filled = 0
        val headStride = slots * c.headDim
        var st = 0
        while (st < n - 1) {
            if (isCancelled()) return ""
            val cl = minOf(c.s, n - 1 - st)
            val x = FloatArray(c.s * c.hidden)
            for (i in 0 until cl) System.arraycopy(rows[st + i], 0, x, i * c.hidden, c.hidden)
            val cs = FloatArray(c.s * c.headDim)
            val sn = FloatArray(c.s * c.headDim)
            for (i in 0 until c.s) {
                val pos = minOf(st + i, c.ctx - 1)
                System.arraycopy(cos, pos * c.headDim, cs, i * c.headDim, c.headDim)
                System.arraycopy(sin, pos * c.headDim, sn, i * c.headDim, c.headDim)
            }
            val mask = FloatArray(c.s * c.ctx) { NEG }
            for (i in 0 until c.s) {
                val row = i * c.ctx
                for (k in 0 until filled) mask[row + k] = 0f
                for (k in 0..i) mask[row + p + k] = 0f
            }
            // pack the first P slots of each head for the prefill graph
            for (l in kv.indices) {
                val src = kv[l]; val dst = kvPast[l]; dst.clear()
                val tmp = FloatArray(p * c.headDim)
                for (h in 0 until c.kvHeads) {
                    src.position(h * headStride); src.get(tmp); dst.put(tmp)
                }
                src.clear(); dst.clear()
            }
            val feeds = HashMap<String, OnnxTensor>()
            try {
                feeds["embeds"] = OnnxTensor.createTensor(e, FloatBuffer.wrap(x), longArrayOf(1, c.s.toLong(), c.hidden.toLong()))
                feeds["cos"] = OnnxTensor.createTensor(e, FloatBuffer.wrap(cs), longArrayOf(1, c.s.toLong(), c.headDim.toLong()))
                feeds["sin"] = OnnxTensor.createTensor(e, FloatBuffer.wrap(sn), longArrayOf(1, c.s.toLong(), c.headDim.toLong()))
                feeds["mask"] = OnnxTensor.createTensor(e, FloatBuffer.wrap(mask), longArrayOf(1, 1, c.s.toLong(), c.ctx.toLong()))
                for (l in 0 until c.layers) for ((k, kind) in listOf("past_key", "past_value").withIndex()) {
                    val name = "${kind}_$l"
                    if (name in prefillInputs) {
                        feeds[name] = OnnxTensor.createTensor(e, kvPast[2 * l + k], longArrayOf(1, c.kvHeads.toLong(), p.toLong(), c.headDim.toLong()))
                    }
                }
                prefill!!.run(feeds).use { r ->
                    // outputs: new_key_0, new_value_0, ... each (1, kvHeads, S, headDim)
                    for (j in 0 until 2 * c.layers) writeKv(kv[j], (r.get(j) as OnnxTensor).floatBuffer, filled, cl, c.s, c)
                }
            } finally {
                feeds.values.forEach { it.close() }
            }
            filled += cl
            st += cl
        }
        val tPre = System.currentTimeMillis()

        // ---- greedy decode ----
        val out = ArrayList<Int>()
        forced?.let { out.addAll(it.toList()) }
        var cur = rows[n - 1]
        val one = 1L
        val kvShape = longArrayOf(1, c.kvHeads.toLong(), slots.toLong(), c.headDim.toLong())
        var lastPartial = 0L
        while (filled < slots) {
            if (isCancelled()) return ""
            val mask = FloatArray(c.ctx) { NEG }
            for (k in 0 until filled) mask[k] = 0f
            mask[c.ctx - 1] = 0f
            val feeds = HashMap<String, OnnxTensor>()
            val tok: Int
            try {
                feeds["embeds"] = OnnxTensor.createTensor(e, FloatBuffer.wrap(cur), longArrayOf(1, one, c.hidden.toLong()))
                feeds["cos"] = OnnxTensor.createTensor(e, FloatBuffer.wrap(cos, filled * c.headDim, c.headDim).slice(), longArrayOf(1, one, c.headDim.toLong()))
                feeds["sin"] = OnnxTensor.createTensor(e, FloatBuffer.wrap(sin, filled * c.headDim, c.headDim).slice(), longArrayOf(1, one, c.headDim.toLong()))
                feeds["mask"] = OnnxTensor.createTensor(e, FloatBuffer.wrap(mask), longArrayOf(1, 1, one, c.ctx.toLong()))
                for (l in 0 until c.layers) {
                    feeds["past_key_$l"] = OnnxTensor.createTensor(e, kv[2 * l], kvShape)
                    feeds["past_value_$l"] = OnnxTensor.createTensor(e, kv[2 * l + 1], kvShape)
                }
                decode!!.run(feeds).use { r ->
                    tok = (r.get(0) as OnnxTensor).intBuffer.get(0)
                    for (j in 0 until 2 * c.layers) writeKv(kv[j], (r.get(1 + j) as OnnxTensor).floatBuffer, filled, 1, 1, c)
                }
            } finally {
                feeds.values.forEach { it.close() }
            }
            filled++
            if (tok in c.eos) break
            out.add(tok)
            cur = embedRow(tok, c)
            val now = System.currentTimeMillis()
            if (now - lastPartial > 150) {
                lastPartial = now
                transcriptOf(out, c.asrText).takeIf { it.isNotEmpty() }?.let(onPartialText)
            }
        }
        val text = transcriptOf(out, c.asrText)
        val tEnd = System.currentTimeMillis()
        Log.i(
            TAG,
            "window ${samples / 16000f}s: enc ${tEnc - t0} ms, prefill ${tPre - tEnc} ms ($n tok), " +
                "decode ${tEnd - tPre} ms (${out.size} tok), lang=${detok(out.takeWhile { it != c.asrText })}",
        )
        return text
    }

    /** Copies [count] new positions (of [srcLen] in the output) into cache slots starting at [at]. */
    private fun writeKv(dst: FloatBuffer, src: FloatBuffer, at: Int, count: Int, srcLen: Int, c: Cfg) {
        val slots = c.ctx - 1
        val row = FloatArray(count * c.headDim)
        for (h in 0 until c.kvHeads) {
            src.position(h * srcLen * c.headDim); src.get(row)
            dst.position((h * slots + at) * c.headDim); dst.put(row)
        }
        dst.clear()
    }

    private fun embedRow(id: Int, c: Cfg): FloatArray {
        val b = embed!!
        val base = id.toLong() * c.hidden * 2
        return FloatArray(c.hidden) { i -> halfToFloat(b.getShort((base + i * 2).toInt())) }
    }

    /** IEEE 754 half → float (Float.float16ToFloat needs API 35). */
    private fun halfToFloat(h: Short): Float {
        val bits = h.toInt() and 0xFFFF
        val sign = (bits ushr 15) shl 31
        val exp = (bits ushr 10) and 0x1F
        val mant = bits and 0x3FF
        val out = when (exp) {
            0 -> if (mant == 0) sign else {
                var m = mant; var e2 = -14
                while (m and 0x400 == 0) { m = m shl 1; e2-- }
                sign or ((e2 + 127) shl 23) or ((m and 0x3FF) shl 13)
            }
            31 -> sign or 0x7F800000 or (mant shl 13)
            else -> sign or ((exp - 15 + 127) shl 23) or (mant shl 13)
        }
        return java.lang.Float.intBitsToFloat(out)
    }
}
