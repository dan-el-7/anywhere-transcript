package com.anywhere.transcript.engine

import java.nio.ByteBuffer

/**
 * JNI bridge to qwen_htp.cpp: Qwen3 decoders (prefill + greedy decode) on the HTP with
 * the KV cache in QNN shared memory. A model is a chain of parts (layer ranges), each a
 * context binary holding a prefill and a decode graph. Used by [QwenAsrEngine] (1 part)
 * and [TranslatorEngine] (4 parts).
 */
object QwenNative {

    init {
        System.loadLibrary("whisper_htp")
    }

    /** Gets the generated ids so far; returning false cancels the decode. */
    fun interface PartialListener {
        fun onPartial(ids: IntArray): Boolean
    }

    /** Returns a handle, or 0 if the NPU sessions can't be created. */
    external fun nativeInit(
        libDir: String, prefillPaths: Array<String>, decodePaths: Array<String>, layers: IntArray,
        kvHeads: Int, headDim: Int, ctx: Int, s: Int, hidden: Int,
        cos: FloatArray, sin: FloatArray,
    ): Long

    /**
     * Prefills [n] rows of [rows] (all prompt tokens but the last), then decodes greedily from
     * [last]. [maxNew] <= 0 means until EOS or a full context. Null on failure or cancel.
     */
    external fun nativeGenerate(
        handle: Long, rows: FloatArray, n: Int, last: FloatArray,
        embed: ByteBuffer, eos: IntArray, maxNew: Int, listener: PartialListener?,
    ): IntArray?

    external fun nativeRelease(handle: Long)

    /** RoPE tables for positions 0 until [ctx]: (cos, sin), each ctx × headDim. */
    fun rope(ctx: Int, headDim: Int, theta: Double): Pair<FloatArray, FloatArray> {
        val half = headDim / 2
        val cos = FloatArray(ctx * headDim)
        val sin = FloatArray(ctx * headDim)
        for (p in 0 until ctx) for (i in 0 until half) {
            val a = p / Math.pow(theta, 2.0 * i / headDim)
            val cv = Math.cos(a).toFloat()
            val sv = Math.sin(a).toFloat()
            cos[p * headDim + i] = cv; cos[p * headDim + i + half] = cv
            sin[p * headDim + i] = sv; sin[p * headDim + i + half] = sv
        }
        return cos to sin
    }
}
