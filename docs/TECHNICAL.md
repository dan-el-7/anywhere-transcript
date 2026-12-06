# Technical notes

The deep end: engines, NPU support, models and the QNN runtime. For the short version see the [README](../README.md).

## Engines

The engine follows the model, with a manual override in
*Settings → Compute backend*. The app always reports honestly which engine it
can actually use:

| Engine | Status | Notes |
|---|---|---|
| **QNN (Hexagon NPU)** | ✅ Works well | Whisper Turbo fp16 as precompiled context binaries (~2 GB/arch, Snapdragon 8 Gen 1 → 8 Elite Gen 5); ~7× realtime on 8 Elite |
| **Qwen3-ASR (QNN)** | ✅ Works | Qwen3-ASR-0.6B fp16, static graphs compiled per arch (~1.9 GB zip); about 4× realtime on 8 Elite in the app. AI Hub profiles the graphs at ~8×; the gap is host-side work per step (fp32↔fp16 I/O and KV-cache copies) |
| **CPU** | ✅ Works everywhere | Including non-Qualcomm SoCs; slower for large models |
| **OpenCL / Vulkan GPU** | ⚠️ Opt-in, iffy | Some Adreno drivers abort uncatchably, so OpenCL stays off unless explicitly picked |

### NPU support: QNN precompiled packages only

**There is no direct/raw NPU support, and there can't be one.** A raw
whisper.cpp model (`.bin` ggml file) will never run on the Hexagon NPU:

- Qualcomm's HTP executes **precompiled, SoC-specific graphs only** — the model
  must be compiled into QAIRT context binaries (a `ctx.onnx` +
  `qairt_context.bin` pair) for *your exact Hexagon version* first.
  A float `.bin`/`.onnx` can never load on the NPU, no matter the runtime.
- App-UID DSP sessions for raw dispatch are **OEM-gated** and fail on retail
  devices.
- Same wall on MediaTek: the NeuroPilot runtime API is vendor-partition only
  for third-party apps.

The NPU is therefore reached exclusively via **QNN precompiled packages**
(Whisper Turbo fp16 compiled by Qualcomm AI Hub per SoC). Direct Hexagon
dispatch ("Engine 1") was removed in v0.2.3; the NPU story is QNN or nothing.

> Want to import your own QNN package? Models → *Import file* now accepts
> AI Hub `.zip` packages too — it sniffs the target arch from the zip, rejects
> wrong-chip builds, and extracts the payload into place. The regular
> `.bin` import path still works exactly as before.

---

## Which QNN package fits my phone?

Context binaries are arch-locked: a build for one Hexagon version loads only
on that DSP. The app reads `Build.SOC_MODEL` and matches it (substring —
Galaxy variants carry suffixes like `SM8750-AC`):

| Hexagon | SoC model | Chips |
|---|---|---|
| v69 | SM8450 / SM8475 | Snapdragon 8 Gen 1 / 8+ Gen 1 |
| v73 | SM8550 / SM8635 / SM7675 / QCS8550 | 8 Gen 2 / 8s Gen 3 / 7+ Gen 3 |
| v75 | SM8650 | Snapdragon 8 Gen 3 |
| v79 | SM8750 | Snapdragon 8 Elite (incl. -AC Galaxy variants) |
| v81 | SM8850 | Snapdragon 8 Elite Gen 5 |

---

## Architecture notes

- `whisper-jni/` — CMake + JNI wrapper (`whisper_jni.cpp`). Backend selection
  maps a backend name (e.g. `OpenCL`) to whisper's `use_gpu`/`gpu_device`
  params; a GPU failure at init falls back to CPU.
- `whisper-jni/opencl_shim/` — generated dlopen shim. Android apps must not
  DT_NEEDED-link vendor `libOpenCL.so` (outside the app linker namespace), so
  the shim resolves every OpenCL entry point with `dlsym` and forwards via
  tail-jump trampolines. If no OpenCL runtime exists, `clGetPlatformIDs`
  returns `CL_PLATFORM_NOT_FOUND_KHR` and ggml registers no GPU device (clean
  CPU fallback). Regenerate with `python3 cmake/gen_opencl_shim.py`.
- `audio/` — MediaExtractor/MediaCodec decode → mono → streaming linear
  resample to 16 kHz (`RateConverter`), windowed output so memory stays
  bounded on 4 GB devices (60/120/300 s windows per tier). Plain WAVs use a
  fast RIFF path. `WavWriter` streams recordings to disk with header patching.
- `transcription/` — `TranscriptionCoordinator` (file pipeline),
  `LiveRecordingSession` (mic capture + chunked live decode), and the
  process-wide `TranscriptionBus` state.
- `data/` — model catalog + OkHttp downloader (resume via Range), DataStore
  settings, QNN zip import, Room history.
- `service/` — foreground services (`mediaProcessing` on API 35+,
  `dataSync` before) with progress + cancel.

## QNN runtime details

Whisper Large-V3-Turbo fp16 as **Qualcomm AI Hub context binaries**, executed
through ONNX Runtime's QNN Execution Provider (`onnxruntime-android-qnn` +
`qnn-runtime` Maven artifacts; native core vendored from
thedevguy/whisper-htp-android, MIT). Packages are downloadable in-app and
extracted to `files/qnn/<arch>/`. A context binary only loads on a QNN runtime
**at least as new** as the QAIRT that compiled it (older runtime → QNN error
5000 at session creation). The Qwen packages are built with QAIRT 2.51, so
`qnn-runtime` must stay ≥ 2.51.0. Design notes:
[docs/QNN_V2_PLAN.md](docs/QNN_V2_PLAN.md).

> Why precompiled? Per Qualcomm's
> [AI Developer Workflow](https://docs.qualcomm.com/doc/80-70029-15B/topic/run-prebuilt-models-and-apps.html)
> ([ONNX on NPU via ORT](https://docs.qualcomm.com/doc/80-70029-15B/topic/run-an-onnx-model-using-ort.html)),
> the NPU cannot run a raw float ONNX the way the CPU does — the model must be
> converted/quantized into a SoC-specific artifact first (a QAIRT `ctx.onnx` /
> `qairt_context.bin`, or a QDQ-quantized ONNX). That is exactly what the
> per-arch zips are: AI Hub compiles Whisper once per Hexagon version in the
> cloud, and the app downloads the binary matching the phone's chip.

Official listings:

- https://huggingface.co/qualcomm/Whisper-Large-V3-Turbo (fp16 — what the app uses)
- https://huggingface.co/qualcomm/Whisper-Large-V3-Turbo-Quantized (w8a16 —
  needs a different decode path, not yet supported)

Both pages are only manifests: their `release_assets.json` points into
Qualcomm's AI Hub S3 bucket (`qaihub-public-assets.s3.us-west-2.amazonaws.com`),
same release (v0.61.0), same bytes the app downloads. The per-chipset zip is
`whisper_large_v3_turbo-precompiled_qnn_onnx-float-<chip>.zip` (underscores —
dashed names 403) and contains exactly `encoder.onnx`,
`encoder_qairt_context.bin`, `decoder.onnx`, `decoder_qairt_context.bin` +
metadata.

### Vocab / special tokens (the trap that costs a day)

The vocab JSON (`whisper_vocab_v3.json`, 51866 entries) stores tokens as a
base64 JSON array, but **all special tokens are empty entries** — you cannot
look up `<|startoftranscript|>` by string. The ids are fixed constants for the
AI Hub exports, and they are *not* the standard ones:

- `EOT = 50257` (argmax cutoff too — see `htp_whisper.cpp`)
- prompt = `[SOT=50258, lang, TRANSCRIBE, NOTIMESTAMPS]`
  - v3 (turbo): `TRANSCRIBE = 50360`, `NOTIMESTAMPS = 50364`
  - v2 (small): `TRANSCRIBE = 50359`, `NOTIMESTAMPS = 50363`
- languages start at `50259` (`<|en|>` = 50259, `<|pt|>` = 50267) in whisper's
  standard language order.

Wrong ids here don't crash — every decode step yields nothing (or EOT
immediately) and transcriptions come back **empty** while looking fast.

### Qwen3-ASR engine (`QwenAsrEngine`)

Package = one zip per Hexagon arch on Hugging Face
(`dan-el-7/qwen3-asr-0.6b-qnn`, `qwen3asr-<arch>.zip`), extracted flat into
`getExternalFilesDir()/qwen/<arch>/`: `encoder.onnx`/`encoder.bin`,
`prefill.onnx`/`decode.onnx` (EPContext wrappers over ONE shared-weight
`decoder.bin`, loaded with `ep.share_ep_contexts=1`), `embed_tokens.f16`
(host-side embedding table, memory-mapped), `tokens.bin` (byte-level vocab for
detokenizing), `qwen3asr.json`.

- Audio runs in 24 s windows; features come from the same native mel as
  Whisper (`HtpWhisper.nativeMel`). Mel frames past the end of the audio must be
  **0**, not the log-mel silence value.
- Encoder: 8 s chunks, mel (1,128,800) + key_bias (1,104) → (1,104,1024).
- Decoder: 512-token context. Prefill takes 128 tokens per call, decode takes 1
  and returns the argmax token id. RoPE (θ=1e6), the additive mask and the KV
  cache are handled on the host. The prefill graph has no last-layer past
  inputs, so only feed the inputs the session actually declares.
- Prompt: chat template with the audio embeddings spliced in after
  `<|audio_start|>`. The transcript is the text after `<asr_text>`, and a forced
  language appends `language <Name><asr_text>` to the prompt.
- Model selection prefers the Qwen package over Whisper Turbo when both are
  downloaded for this chip.
- Prefill and decode run natively (`whisper-jni/htp/qwen_htp.cpp`, ORT C API).
  The KV cache (~117 MB fp32) is allocated once in QNN HTP shared memory
  (`enable_htp_shared_memory_allocator`) and bound with IoBinding, so a decode
  step only writes the new K/V row instead of copying the whole cache into the
  NPU. If native init fails, the Kotlin path in `QwenAsrEngine` does the same
  work through the Java API, which is slower because it copies the cache on every run.

### Translator (`TranslatorEngine`)

"Translate to English" after any engine: Qwen3-1.7B (fp16) on the NPU, one zip per
Hexagon arch on Hugging Face (`dan-el-7/qwen3-1.7b-qnn`, `qwen3mt-<arch>.zip`),
extracted flat into `getExternalFilesDir()/translator/<arch>/`.

- The 28 layers are 4 parts of 7. Each part is a prefill + decode pair sharing one
  context binary (`p<i>.bin`). Parts 0–2 hand the hidden state to the next part;
  part 3's decode returns the greedy token. Same 512-slot cache, 128-token prefill
  and host-side RoPE/mask as Qwen3-ASR, run by the same native runner
  (`QwenNative`, `qwen_htp.cpp`), which takes any number of parts.
- Tokenizing is done in Kotlin (`QwenBpe`: NFC, Qwen2 pre-tokenizer regex,
  byte-level BPE from `tokens.bin` + `merges.bin`). The prompt is Qwen's chat
  template with thinking off; ids come from `qwen3mt.json`.
- Text goes in pieces of at most 200 tokens, cut at sentence ends. The coordinator
  releases the speech engine first, then loads the translator, then releases it.
- When the translator is downloaded it is used for every model, Whisper included.
  Without it, Whisper falls back to its own translate task (weak on Turbo).

### Debugging

logcat tags: `QnnWhisper` (engine), `HtpWhisper` (native decode/encode timings),
`WhisperMel` (features), `Transcription` (pipeline), `LiveRecord` (mic +
live chunks), `QwenAsr` (Qwen engine timings). A healthy run logs `encoder: ~630 ms on HTP` then
`decoder: N steps … tokens … avg_p=…`.

In the app: *Settings → Compute backend* offers **QNN**, **GPU (opt-in)** and
**CPU**, with *Auto* as the default. Every engine degrades gracefully to CPU.

Local patches carried on top of the vendored `whisper-src` (v1.9.3):

- `ggml/src/ggml-hexagon/htp-drv.cpp` — dlopens `libcdsprpc.so` from absolute
  vendor paths as well as by plain name.

