// Qwen3-ASR decoder (prefill + greedy decode) on the HTP via ONNX Runtime's C API.
//
// Why native: every decode step feeds the full KV cache (28 layers x K/V x
// 8 x 511 x 128 fp32 = ~117 MB). Through the Java API ORT copies all of it into
// NPU-visible memory on every Run. Here the cache lives in QNN HTP shared memory
// (rpcmem) and is bound once with IoBinding, so the NPU reads it in place and a
// step only writes the one new K/V row per head.
//
// Graph contract (see docs/TECHNICAL.md, "Qwen3-ASR engine"):
//   inputs  embeds (1,S,H), cos/sin (1,S,D), mask (1,1,S,CTX),
//           past_key_i/past_value_i (1,KVH,CTX-S,D) — prefill lacks the last layer's
//   outputs decode: output_0 = argmax token (int32 [1,1]), output_1.. = new K/V (1,KVH,1,D)
//           prefill: output_0.. = new K/V (1,KVH,S,D)
// libonnxruntime.so is dlopen'd (already loaded by the Java ORT in this process).

#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include <string>
#include <vector>

#include "onnxruntime_c_api.h"

#define TAG "QwenAsr"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

constexpr float NEG = -1e4f;  // matches the Kotlin path's masked value

struct Graph {
    OrtSession* session = nullptr;
    OrtAllocator* alloc = nullptr;  // shared-memory allocator, or null when unavailable
    OrtIoBinding* binding = nullptr;
    std::vector<OrtValue*> values;  // every bound tensor (released on destroy)
};

struct Qwen {
    void* ortLib = nullptr;
    const OrtApi* api = nullptr;
    OrtEnv* env = nullptr;
    OrtMemoryInfo* cpu = nullptr;
    bool shared = false;
    int layers = 0, kvh = 0, hd = 0, ctx = 0, s = 0, hidden = 0;
    Graph pre, dec;
    // decode graph buffers
    float* dEmb = nullptr; float* dCos = nullptr; float* dSin = nullptr; float* dMask = nullptr;
    int32_t* dTok = nullptr;
    std::vector<float*> kv;      // 2*layers caches (KVH, CTX-1, D) — the decode graph's past inputs
    std::vector<float*> dNew;    // 2*layers new K/V (KVH, 1, D)
    // prefill graph buffers
    float* pEmb = nullptr; float* pCos = nullptr; float* pSin = nullptr; float* pMask = nullptr;
    std::vector<float*> kvPast;  // 2*layers packed past (KVH, CTX-S, D); null where the graph has no input
    std::vector<float*> pNew;    // 2*layers new K/V (KVH, S, D)
    std::vector<float> cosT, sinT;  // RoPE tables (CTX, D)
};

bool check(const OrtApi* api, OrtStatus* st, const char* what) {
    if (!st) return true;
    LOGE("%s failed: %s", what, api->GetErrorMessage(st));
    api->ReleaseStatus(st);
    return false;
}

double nowMs() {
    timespec t{};
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1e3 + t.tv_nsec / 1e6;
}

OrtSession* createSession(Qwen* q, const std::string& path, const std::string& libDir, bool sharedMem) {
    const OrtApi* api = q->api;
    OrtSessionOptions* opts = nullptr;
    if (!check(api, api->CreateSessionOptions(&opts), "CreateSessionOptions")) return nullptr;
    check(api, api->SetSessionGraphOptimizationLevel(opts, ORT_DISABLE_ALL), "optimization level");
    std::string backend = libDir + "/libQnnHtp.so";
    // high_performance, not burst: burst overheats passively cooled devices (see htp_whisper.cpp)
    const char* keys[] = {"backend_path", "htp_performance_mode", "enable_htp_shared_memory_allocator"};
    const char* vals[] = {backend.c_str(), "high_performance", sharedMem ? "1" : "0"};
    OrtSession* session = nullptr;
    bool ok = check(api, api->SessionOptionsAppendExecutionProvider(opts, "QNN", keys, vals, 3), "AppendExecutionProvider(QNN)") &&
              // prefill + decode are two graphs of ONE context binary: load it once
              check(api, api->AddSessionConfigEntry(opts, "ep.share_ep_contexts", "1"), "share_ep_contexts") &&
              // a graph that can't run on the NPU must fail, not crawl on the CPU
              check(api, api->AddSessionConfigEntry(opts, "session.disable_cpu_ep_fallback", "1"), "disable_cpu_ep_fallback") &&
              check(api, api->CreateSession(q->env, path.c_str(), opts, &session), path.c_str());
    api->ReleaseSessionOptions(opts);
    return ok ? session : nullptr;
}

std::vector<std::string> inputNames(Qwen* q, OrtSession* s) {
    std::vector<std::string> names;
    OrtAllocator* a = nullptr;
    if (!check(q->api, q->api->GetAllocatorWithDefaultOptions(&a), "allocator")) return names;
    size_t n = 0;
    if (!check(q->api, q->api->SessionGetInputCount(s, &n), "input count")) return names;
    for (size_t i = 0; i < n; i++) {
        char* name = nullptr;
        if (check(q->api, q->api->SessionGetInputName(s, i, a, &name), "input name")) {
            names.emplace_back(name);
            a->Free(a, name);
        }
    }
    return names;
}

// Allocates a tensor (shared memory when available), binds it, returns its data pointer.
template <typename T>
T* bind(Qwen* q, Graph& g, const char* name, std::vector<int64_t> shape, ONNXTensorElementDataType type, bool input) {
    const OrtApi* api = q->api;
    OrtValue* v = nullptr;
    bool ok;
    if (g.alloc) {
        ok = check(api, api->CreateTensorAsOrtValue(g.alloc, shape.data(), shape.size(), type, &v), name);
    } else {
        size_t n = 1;
        for (auto d : shape) n *= (size_t)d;
        void* buf = calloc(n, sizeof(T));  // owned by us: freed in releaseGraph
        ok = buf && check(api, api->CreateTensorWithDataAsOrtValue(q->cpu, buf, n * sizeof(T), shape.data(), shape.size(), type, &v), name);
        if (!ok) free(buf);
    }
    if (!ok) return nullptr;
    g.values.push_back(v);
    void* p = nullptr;
    if (!check(api, api->GetTensorMutableData(v, &p), "data")) return nullptr;
    ok = input ? check(api, api->BindInput(g.binding, name, v), name) : check(api, api->BindOutput(g.binding, name, v), name);
    if (!ok) return nullptr;
    size_t n = 1;
    for (auto d : shape) n *= (size_t)d;
    memset(p, 0, n * sizeof(T));
    return static_cast<T*>(p);
}

bool setupGraph(Qwen* q, Graph& g) {
    const OrtApi* api = q->api;
    if (!check(api, api->CreateIoBinding(g.session, &g.binding), "CreateIoBinding")) return false;
    if (!q->shared) return true;
    OrtMemoryInfo* info = nullptr;
    if (!check(api, api->CreateMemoryInfo("QnnHtpShared", OrtDeviceAllocator, 0, OrtMemTypeDefault, &info), "QnnHtpShared info"))
        return false;
    bool ok = check(api, api->CreateAllocator(g.session, info, &g.alloc), "QnnHtpShared allocator");
    api->ReleaseMemoryInfo(info);
    return ok;
}

void releaseGraph(const OrtApi* api, Graph& g) {
    if (g.binding) api->ReleaseIoBinding(g.binding);
    for (auto* v : g.values) {
        if (!g.alloc) {  // CPU fallback: we own the buffer behind the tensor
            void* p = nullptr;
            if (check(api, api->GetTensorMutableData(v, &p), "data")) free(p);
        }
        api->ReleaseValue(v);
    }
    if (g.alloc) api->ReleaseAllocator(g.alloc);
    if (g.session) api->ReleaseSession(g.session);
    g = Graph{};
}

void destroy(Qwen* q) {
    if (!q) return;
    if (q->api) {
        releaseGraph(q->api, q->dec);
        releaseGraph(q->api, q->pre);
        if (q->cpu) q->api->ReleaseMemoryInfo(q->cpu);
        if (q->env) q->api->ReleaseEnv(q->env);
    }
    if (q->ortLib) dlclose(q->ortLib);
    delete q;
}

bool buildBuffers(Qwen* q, const std::vector<std::string>& preInputs) {
    const auto F = ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT;
    const int64_t L = q->layers, KVH = q->kvh, D = q->hd, CTX = q->ctx, S = q->s, H = q->hidden;
    auto has = [&](const std::string& n) {
        for (auto& x : preInputs) if (x == n) return true;
        return false;
    };
    Graph& d = q->dec;
    if (!(q->dEmb = bind<float>(q, d, "embeds", {1, 1, H}, F, true))) return false;
    if (!(q->dCos = bind<float>(q, d, "cos", {1, 1, D}, F, true))) return false;
    if (!(q->dSin = bind<float>(q, d, "sin", {1, 1, D}, F, true))) return false;
    if (!(q->dMask = bind<float>(q, d, "mask", {1, 1, 1, CTX}, F, true))) return false;
    q->kv.assign(2 * L, nullptr);
    q->dNew.assign(2 * L, nullptr);
    for (int l = 0; l < L; l++) for (int k = 0; k < 2; k++) {
        std::string name = std::string(k ? "past_value_" : "past_key_") + std::to_string(l);
        if (!(q->kv[2 * l + k] = bind<float>(q, d, name.c_str(), {1, KVH, CTX - 1, D}, F, true))) return false;
    }
    if (!(q->dTok = bind<int32_t>(q, d, "output_0", {1, 1}, ONNX_TENSOR_ELEMENT_DATA_TYPE_INT32, false))) return false;
    for (int j = 0; j < 2 * L; j++) {
        std::string name = "output_" + std::to_string(1 + j);
        if (!(q->dNew[j] = bind<float>(q, d, name.c_str(), {1, KVH, 1, D}, F, false))) return false;
    }

    Graph& p = q->pre;
    if (!(q->pEmb = bind<float>(q, p, "embeds", {1, S, H}, F, true))) return false;
    if (!(q->pCos = bind<float>(q, p, "cos", {1, S, D}, F, true))) return false;
    if (!(q->pSin = bind<float>(q, p, "sin", {1, S, D}, F, true))) return false;
    if (!(q->pMask = bind<float>(q, p, "mask", {1, 1, S, CTX}, F, true))) return false;
    q->kvPast.assign(2 * L, nullptr);
    q->pNew.assign(2 * L, nullptr);
    for (int l = 0; l < L; l++) for (int k = 0; k < 2; k++) {
        std::string name = std::string(k ? "past_value_" : "past_key_") + std::to_string(l);
        if (!has(name)) continue;  // prefill has no inputs for the last layer's past
        if (!(q->kvPast[2 * l + k] = bind<float>(q, p, name.c_str(), {1, KVH, CTX - S, D}, F, true))) return false;
    }
    for (int j = 0; j < 2 * L; j++) {
        std::string name = "output_" + std::to_string(j);
        if (!(q->pNew[j] = bind<float>(q, p, name.c_str(), {1, KVH, S, D}, F, false))) return false;
    }
    return true;
}

// new K/V rows [0, count) of an (KVH, srcLen, D) output → cache slots [at, at+count)
void writeKv(const Qwen* q, float* dst, const float* src, int at, int count, int srcLen) {
    const int slots = q->ctx - 1, D = q->hd;
    for (int h = 0; h < q->kvh; h++)
        memcpy(dst + ((size_t)h * slots + at) * D, src + (size_t)h * srcLen * D, (size_t)count * D * sizeof(float));
}

inline float halfToFloat(uint16_t b) {
    __fp16 h;
    memcpy(&h, &b, 2);
    return (float)h;
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_anywhere_transcript_engine_QwenAsrEngine_nativeInit(
    JNIEnv* env, jobject, jstring jLibDir, jstring jPrefill, jstring jDecode,
    jint layers, jint kvHeads, jint headDim, jint ctx, jint s, jint hidden,
    jfloatArray jCos, jfloatArray jSin) {
    auto str = [&](jstring j) {
        const char* c = env->GetStringUTFChars(j, nullptr);
        std::string r = c ? c : "";
        if (c) env->ReleaseStringUTFChars(j, c);
        return r;
    };
    std::string libDir = str(jLibDir), prePath = str(jPrefill), decPath = str(jDecode);
    auto* q = new Qwen();
    q->layers = layers; q->kvh = kvHeads; q->hd = headDim; q->ctx = ctx; q->s = s; q->hidden = hidden;
    q->cosT.resize((size_t)ctx * headDim);
    q->sinT.resize((size_t)ctx * headDim);
    env->GetFloatArrayRegion(jCos, 0, ctx * headDim, q->cosT.data());
    env->GetFloatArrayRegion(jSin, 0, ctx * headDim, q->sinT.data());

    q->ortLib = dlopen((libDir + "/libonnxruntime.so").c_str(), RTLD_NOW | RTLD_LOCAL);
    auto getApiBase = q->ortLib ? reinterpret_cast<const OrtApiBase* (*)()>(dlsym(q->ortLib, "OrtGetApiBase")) : nullptr;
    q->api = getApiBase ? getApiBase()->GetApi(ORT_API_VERSION) : nullptr;
    if (!q->api) { LOGE("ORT C API unavailable"); destroy(q); return 0; }
    const OrtApi* api = q->api;
    if (!check(api, api->CreateEnv(ORT_LOGGING_LEVEL_WARNING, "QwenAsr", &q->env), "CreateEnv") ||
        !check(api, api->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &q->cpu), "CpuMemoryInfo")) {
        destroy(q);
        return 0;
    }
    double t0 = nowMs();
    // Shared memory first; if the runtime can't give it, plain CPU buffers still skip the Java-side copies.
    for (int attempt = 0; attempt < 2; attempt++) {
        q->shared = attempt == 0;
        q->pre.session = createSession(q, prePath, libDir, q->shared);
        q->dec.session = q->pre.session ? createSession(q, decPath, libDir, q->shared) : nullptr;
        bool ok = q->dec.session && setupGraph(q, q->pre) && setupGraph(q, q->dec) &&
                  buildBuffers(q, inputNames(q, q->pre.session));
        if (ok) break;
        releaseGraph(api, q->dec);
        releaseGraph(api, q->pre);
        if (attempt == 1) { destroy(q); return 0; }
        LOGE("shared-memory setup failed; retrying with CPU buffers");
    }
    LOGI("native decoder up in %.0f ms (%s buffers)", nowMs() - t0, q->shared ? "HTP shared" : "CPU");
    return reinterpret_cast<jlong>(q);
}

// Prefill [rows] (n x hidden, all but the last prompt token), then greedy-decode
// from [last] until EOS or the context fills. Embeddings for generated tokens come
// from [embed] (vocab x hidden fp16, direct buffer). [listener].onPartial(int[]) gets
// the ids so far every ~150 ms and returns false to cancel. Returns the generated ids
// (EOS excluded), or null on failure / cancel.
extern "C" JNIEXPORT jintArray JNICALL
Java_com_anywhere_transcript_engine_QwenAsrEngine_nativeGenerate(
    JNIEnv* env, jobject, jlong handle, jfloatArray jRows, jint n, jfloatArray jLast,
    jobject jEmbed, jintArray jEos, jobject listener) {
    auto* q = reinterpret_cast<Qwen*>(handle);
    if (!q) return nullptr;
    const OrtApi* api = q->api;
    const int H = q->hidden, D = q->hd, CTX = q->ctx, S = q->s, P = CTX - S, slots = CTX - 1, L2 = 2 * q->layers;
    const auto* embed = static_cast<const uint16_t*>(env->GetDirectBufferAddress(jEmbed));
    if (!embed) { LOGE("embedding table is not a direct buffer"); return nullptr; }
    std::vector<int> eos(env->GetArrayLength(jEos));
    env->GetIntArrayRegion(jEos, 0, (jsize)eos.size(), eos.data());
    jclass lc = listener ? env->GetObjectClass(listener) : nullptr;
    jmethodID onPartial = lc ? env->GetMethodID(lc, "onPartial", "([I)Z") : nullptr;

    double t0 = nowMs();
    for (auto* b : q->kv) memset(b, 0, (size_t)q->kvh * slots * D * sizeof(float));

    // ---- prefill in S-token chunks ----
    std::vector<float> rows((size_t)n * H);
    env->GetFloatArrayRegion(jRows, 0, n * H, rows.data());
    int filled = 0;
    for (int st = 0; st < n; st += S) {
        const int cl = n - st < S ? n - st : S;
        memset(q->pEmb, 0, (size_t)S * H * sizeof(float));
        memcpy(q->pEmb, rows.data() + (size_t)st * H, (size_t)cl * H * sizeof(float));
        for (int i = 0; i < S; i++) {
            int pos = st + i < CTX - 1 ? st + i : CTX - 1;
            memcpy(q->pCos + (size_t)i * D, q->cosT.data() + (size_t)pos * D, D * sizeof(float));
            memcpy(q->pSin + (size_t)i * D, q->sinT.data() + (size_t)pos * D, D * sizeof(float));
        }
        for (int i = 0; i < S; i++) {
            float* row = q->pMask + (size_t)i * CTX;
            for (int k = 0; k < CTX; k++) row[k] = NEG;
            for (int k = 0; k < filled; k++) row[k] = 0.f;
            for (int k = 0; k <= i; k++) row[P + k] = 0.f;
        }
        // pack the first P cache slots of each head (only `filled` of them are live)
        for (int j = 0; j < L2; j++) {
            if (!q->kvPast[j]) continue;
            for (int h = 0; h < q->kvh; h++)
                memcpy(q->kvPast[j] + (size_t)h * P * D, q->kv[j] + (size_t)h * slots * D, (size_t)filled * D * sizeof(float));
        }
        if (!check(api, api->RunWithBinding(q->pre.session, nullptr, q->pre.binding), "prefill")) return nullptr;
        for (int j = 0; j < L2; j++) writeKv(q, q->kv[j], q->pNew[j], filled, cl, S);
        filled += cl;
    }
    double tPre = nowMs();

    // ---- greedy decode ----
    std::vector<jint> out;
    env->GetFloatArrayRegion(jLast, 0, H, q->dEmb);
    for (int k = 0; k < CTX; k++) q->dMask[k] = NEG;
    for (int k = 0; k < filled; k++) q->dMask[k] = 0.f;
    q->dMask[CTX - 1] = 0.f;
    double lastPartial = 0;
    bool cancelled = false;
    while (filled < slots) {
        memcpy(q->dCos, q->cosT.data() + (size_t)filled * D, D * sizeof(float));
        memcpy(q->dSin, q->sinT.data() + (size_t)filled * D, D * sizeof(float));
        if (!check(api, api->RunWithBinding(q->dec.session, nullptr, q->dec.binding), "decode")) return nullptr;
        const int tok = q->dTok[0];
        for (int j = 0; j < L2; j++) writeKv(q, q->kv[j], q->dNew[j], filled, 1, 1);
        q->dMask[filled] = 0.f;
        filled++;
        bool stop = false;
        for (int e : eos) stop |= tok == e;
        if (stop) break;
        out.push_back(tok);
        const uint16_t* er = embed + (size_t)tok * H;
        for (int i = 0; i < H; i++) q->dEmb[i] = halfToFloat(er[i]);
        double now = nowMs();
        if (onPartial && now - lastPartial > 150) {
            lastPartial = now;
            jintArray part = env->NewIntArray((jsize)out.size());
            env->SetIntArrayRegion(part, 0, (jsize)out.size(), out.data());
            bool go = env->CallBooleanMethod(listener, onPartial, part);
            env->DeleteLocalRef(part);
            if (env->ExceptionCheck()) { env->ExceptionClear(); go = false; }
            if (!go) { cancelled = true; break; }
        }
    }
    double tEnd = nowMs();
    LOGI("native: prefill %.0f ms (%d tok), decode %.0f ms (%zu tok, %.1f ms/tok)",
         tPre - t0, n, tEnd - tPre, out.size(), out.empty() ? 0.0 : (tEnd - tPre) / out.size());
    if (lc) env->DeleteLocalRef(lc);
    if (cancelled) return nullptr;
    jintArray res = env->NewIntArray((jsize)out.size());
    env->SetIntArrayRegion(res, 0, (jsize)out.size(), out.data());
    return res;
}

extern "C" JNIEXPORT void JNICALL
Java_com_anywhere_transcript_engine_QwenAsrEngine_nativeRelease(JNIEnv*, jobject, jlong handle) {
    destroy(reinterpret_cast<Qwen*>(handle));
}
