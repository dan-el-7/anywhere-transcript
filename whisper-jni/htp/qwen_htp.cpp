// Qwen3 decoders (prefill + greedy decode) on the HTP via ONNX Runtime's C API.
// Used for Qwen3-ASR's text decoder (1 part) and the Qwen3 translator (4 parts).
//
// Why native: every decode step feeds the full KV cache (28 layers x K/V x
// 8 x 511 x 128 fp32 = ~117 MB). Through the Java API ORT copies all of it into
// NPU-visible memory on every Run. Here the cache lives in QNN HTP shared memory
// (rpcmem) and is bound once with IoBinding, so the NPU reads it in place and a
// step only writes the one new K/V row per head.
//
// A model is a chain of parts (layer ranges), each a context binary with a prefill
// graph (S tokens) and a decode graph (1 token) sharing weights. Graph contract
// (see docs/TECHNICAL.md):
//   inputs  embeds (1,S,H) — token embeddings for part 0, the previous part's hidden after —
//           cos/sin (1,S,D), mask (1,1,S,CTX) additive over [past P | new S],
//           past_key_j/past_value_j (1,KVH,CTX-S,D) for the part's layers j (prefill of the
//           last part lacks its last layer's: unused without a head)
//   outputs non-last parts: output_0 = hidden (1,S,H), then new K/V (1,KVH,S,D) per layer
//           last part, decode: output_0 = argmax token (int32 [1,1]), then new K/V
//           last part, prefill: new K/V only, from output_0
// libonnxruntime.so is dlopen'd (already loaded by the Java ORT in this process).

#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include <memory>
#include <string>
#include <vector>

#include "onnxruntime_c_api.h"

#define TAG "QwenAsr"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

constexpr float NEG = -1e4f;  // masked logit offset, as in the export

struct Graph {
    OrtSession* session = nullptr;
    OrtAllocator* alloc = nullptr;  // shared-memory allocator, or null when unavailable
    OrtIoBinding* binding = nullptr;
    std::vector<OrtValue*> values;  // every bound tensor (released on destroy)
};

struct Part {
    int layers = 0;
    bool last = false;
    Graph pre, dec;
    // decode graph
    float *dIn = nullptr, *dCos = nullptr, *dSin = nullptr, *dMask = nullptr, *dHidden = nullptr;
    int32_t* dTok = nullptr;
    std::vector<float*> kv;    // 2*layers caches (KVH, CTX-1, D) — the decode graph's past inputs
    std::vector<float*> dNew;  // 2*layers new K/V (KVH, 1, D)
    // prefill graph
    float *pIn = nullptr, *pCos = nullptr, *pSin = nullptr, *pMask = nullptr, *pHidden = nullptr;
    std::vector<float*> kvPast;  // 2*layers packed past (KVH, CTX-S, D); null where the graph has no input
    std::vector<float*> pNew;    // 2*layers new K/V (KVH, S, D)
};

struct Model {
    void* ortLib = nullptr;
    const OrtApi* api = nullptr;
    OrtEnv* env = nullptr;
    OrtMemoryInfo* cpu = nullptr;
    bool shared = false;
    int kvh = 0, hd = 0, ctx = 0, s = 0, hidden = 0;
    std::vector<std::unique_ptr<Part>> parts;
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

OrtSession* createSession(Model* q, const std::string& path, const std::string& libDir) {
    const OrtApi* api = q->api;
    OrtSessionOptions* opts = nullptr;
    if (!check(api, api->CreateSessionOptions(&opts), "CreateSessionOptions")) return nullptr;
    std::string backend = libDir + "/libQnnHtp.so";
    // high_performance, not burst: burst overheats passively cooled devices (see htp_whisper.cpp)
    const char* keys[] = {"backend_path", "htp_performance_mode", "enable_htp_shared_memory_allocator"};
    const char* vals[] = {backend.c_str(), "high_performance", q->shared ? "1" : "0"};
    OrtSession* session = nullptr;
    bool ok = check(api, api->SetSessionGraphOptimizationLevel(opts, ORT_DISABLE_ALL), "optimization level") &&
              check(api, api->SessionOptionsAppendExecutionProvider(opts, "QNN", keys, vals, 3), "AppendExecutionProvider(QNN)") &&
              // a part's prefill + decode are two graphs of ONE context binary: load it once
              check(api, api->AddSessionConfigEntry(opts, "ep.share_ep_contexts", "1"), "share_ep_contexts") &&
              // a graph that can't run on the NPU must fail, not crawl on the CPU
              check(api, api->AddSessionConfigEntry(opts, "session.disable_cpu_ep_fallback", "1"), "disable_cpu_ep_fallback") &&
              check(api, api->CreateSession(q->env, path.c_str(), opts, &session), path.c_str());
    api->ReleaseSessionOptions(opts);
    return ok ? session : nullptr;
}

std::vector<std::string> inputNames(Model* q, OrtSession* s) {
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

// Allocates a tensor (shared memory when available), binds it, returns its zeroed data pointer.
template <typename T>
T* bind(Model* q, Graph& g, const std::string& name, std::vector<int64_t> shape, ONNXTensorElementDataType type, bool input) {
    const OrtApi* api = q->api;
    size_t n = 1;
    for (auto d : shape) n *= (size_t)d;
    OrtValue* v = nullptr;
    bool ok;
    if (g.alloc) {
        ok = check(api, api->CreateTensorAsOrtValue(g.alloc, shape.data(), shape.size(), type, &v), name.c_str());
    } else {
        void* buf = calloc(n, sizeof(T));  // owned by us: freed in releaseGraph
        ok = buf && check(api, api->CreateTensorWithDataAsOrtValue(q->cpu, buf, n * sizeof(T), shape.data(), shape.size(), type, &v), name.c_str());
        if (!ok) free(buf);
    }
    if (!ok) return nullptr;
    g.values.push_back(v);
    void* p = nullptr;
    if (!check(api, api->GetTensorMutableData(v, &p), "data")) return nullptr;
    ok = input ? check(api, api->BindInput(g.binding, name.c_str(), v), name.c_str())
               : check(api, api->BindOutput(g.binding, name.c_str(), v), name.c_str());
    if (!ok) return nullptr;
    memset(p, 0, n * sizeof(T));
    return static_cast<T*>(p);
}

bool setupGraph(Model* q, Graph& g) {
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

void releaseParts(Model* q) {
    for (auto& p : q->parts) {
        releaseGraph(q->api, p->dec);
        releaseGraph(q->api, p->pre);
    }
}

void destroy(Model* q) {
    if (!q) return;
    if (q->api) {
        releaseParts(q);
        if (q->cpu) q->api->ReleaseMemoryInfo(q->cpu);
        if (q->env) q->api->ReleaseEnv(q->env);
    }
    if (q->ortLib) dlclose(q->ortLib);
    delete q;
}

std::string kvName(int j, int k) { return std::string(k ? "past_value_" : "past_key_") + std::to_string(j); }

bool buildPart(Model* q, Part& t) {
    const auto F = ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT;
    const int64_t L = t.layers, KVH = q->kvh, D = q->hd, CTX = q->ctx, S = q->s, H = q->hidden;
    Graph& d = t.dec;
    if (!(t.dIn = bind<float>(q, d, "embeds", {1, 1, H}, F, true))) return false;
    if (!(t.dCos = bind<float>(q, d, "cos", {1, 1, D}, F, true))) return false;
    if (!(t.dSin = bind<float>(q, d, "sin", {1, 1, D}, F, true))) return false;
    if (!(t.dMask = bind<float>(q, d, "mask", {1, 1, 1, CTX}, F, true))) return false;
    t.kv.assign(2 * L, nullptr);
    t.dNew.assign(2 * L, nullptr);
    for (int j = 0; j < L; j++) for (int k = 0; k < 2; k++)
        if (!(t.kv[2 * j + k] = bind<float>(q, d, kvName(j, k), {1, KVH, CTX - 1, D}, F, true))) return false;
    if (t.last) {
        if (!(t.dTok = bind<int32_t>(q, d, "output_0", {1, 1}, ONNX_TENSOR_ELEMENT_DATA_TYPE_INT32, false))) return false;
    } else {
        if (!(t.dHidden = bind<float>(q, d, "output_0", {1, 1, H}, F, false))) return false;
    }
    for (int j = 0; j < 2 * L; j++)
        if (!(t.dNew[j] = bind<float>(q, d, "output_" + std::to_string(1 + j), {1, KVH, 1, D}, F, false))) return false;

    Graph& p = t.pre;
    auto names = inputNames(q, p.session);
    auto has = [&](const std::string& n) {
        for (auto& x : names) if (x == n) return true;
        return false;
    };
    if (!(t.pIn = bind<float>(q, p, "embeds", {1, S, H}, F, true))) return false;
    if (!(t.pCos = bind<float>(q, p, "cos", {1, S, D}, F, true))) return false;
    if (!(t.pSin = bind<float>(q, p, "sin", {1, S, D}, F, true))) return false;
    if (!(t.pMask = bind<float>(q, p, "mask", {1, 1, S, CTX}, F, true))) return false;
    t.kvPast.assign(2 * L, nullptr);
    t.pNew.assign(2 * L, nullptr);
    for (int j = 0; j < L; j++) for (int k = 0; k < 2; k++) {
        if (!has(kvName(j, k))) continue;
        if (!(t.kvPast[2 * j + k] = bind<float>(q, p, kvName(j, k), {1, KVH, CTX - S, D}, F, true))) return false;
    }
    const int first = t.last ? 0 : 1;  // non-last prefill graphs lead with the hidden state
    if (!t.last && !(t.pHidden = bind<float>(q, p, "output_0", {1, S, H}, F, false))) return false;
    for (int j = 0; j < 2 * L; j++)
        if (!(t.pNew[j] = bind<float>(q, p, "output_" + std::to_string(first + j), {1, KVH, S, D}, F, false))) return false;
    return true;
}

// new K/V rows [0, count) of an (KVH, srcLen, D) output → cache slots [at, at+count)
void writeKv(const Model* q, float* dst, const float* src, int at, int count, int srcLen) {
    const int slots = q->ctx - 1, D = q->hd;
    for (int h = 0; h < q->kvh; h++)
        memcpy(dst + ((size_t)h * slots + at) * D, src + (size_t)h * srcLen * D, (size_t)count * D * sizeof(float));
}

inline float halfToFloat(uint16_t b) {
    __fp16 h;
    memcpy(&h, &b, 2);
    return (float)h;
}

std::string jstr(JNIEnv* env, jstring j) {
    const char* c = env->GetStringUTFChars(j, nullptr);
    std::string r = c ? c : "";
    if (c) env->ReleaseStringUTFChars(j, c);
    return r;
}

}  // namespace

// prefillPaths/decodePaths/layers: one entry per part, in order.
extern "C" JNIEXPORT jlong JNICALL
Java_com_anywhere_transcript_engine_QwenNative_nativeInit(
    JNIEnv* env, jobject, jstring jLibDir, jobjectArray jPrefill, jobjectArray jDecode, jintArray jLayers,
    jint kvHeads, jint headDim, jint ctx, jint s, jint hidden, jfloatArray jCos, jfloatArray jSin) {
    const std::string libDir = jstr(env, jLibDir);
    const int nParts = env->GetArrayLength(jLayers);
    std::vector<jint> layers(nParts);
    env->GetIntArrayRegion(jLayers, 0, nParts, layers.data());
    std::vector<std::string> pre(nParts), dec(nParts);
    for (int i = 0; i < nParts; i++) {
        auto a = (jstring)env->GetObjectArrayElement(jPrefill, i);
        auto b = (jstring)env->GetObjectArrayElement(jDecode, i);
        pre[i] = jstr(env, a); dec[i] = jstr(env, b);
        env->DeleteLocalRef(a); env->DeleteLocalRef(b);
    }
    auto* q = new Model();
    q->kvh = kvHeads; q->hd = headDim; q->ctx = ctx; q->s = s; q->hidden = hidden;
    q->cosT.resize((size_t)ctx * headDim);
    q->sinT.resize((size_t)ctx * headDim);
    env->GetFloatArrayRegion(jCos, 0, ctx * headDim, q->cosT.data());
    env->GetFloatArrayRegion(jSin, 0, ctx * headDim, q->sinT.data());

    q->ortLib = dlopen((libDir + "/libonnxruntime.so").c_str(), RTLD_NOW | RTLD_LOCAL);
    auto getApiBase = q->ortLib ? reinterpret_cast<const OrtApiBase* (*)()>(dlsym(q->ortLib, "OrtGetApiBase")) : nullptr;
    q->api = getApiBase ? getApiBase()->GetApi(ORT_API_VERSION) : nullptr;
    if (!q->api) { LOGE("ORT C API unavailable"); destroy(q); return 0; }
    const OrtApi* api = q->api;
    if (!check(api, api->CreateEnv(ORT_LOGGING_LEVEL_WARNING, "QwenNative", &q->env), "CreateEnv") ||
        !check(api, api->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &q->cpu), "CpuMemoryInfo")) {
        destroy(q);
        return 0;
    }
    double t0 = nowMs();
    // Shared memory first; if the runtime can't give it, plain CPU buffers still skip the Java-side copies.
    for (int attempt = 0; attempt < 2; attempt++) {
        q->shared = attempt == 0;
        bool ok = true;
        for (int i = 0; i < nParts && ok; i++) {
            auto t = std::make_unique<Part>();
            t->layers = layers[i];
            t->last = i == nParts - 1;
            t->pre.session = createSession(q, pre[i], libDir);
            t->dec.session = t->pre.session ? createSession(q, dec[i], libDir) : nullptr;
            ok = t->dec.session && setupGraph(q, t->pre) && setupGraph(q, t->dec) && buildPart(q, *t);
            q->parts.push_back(std::move(t));
        }
        if (ok) break;
        releaseParts(q);
        q->parts.clear();
        if (attempt == 1) { destroy(q); return 0; }
        LOGE("shared-memory setup failed; retrying with CPU buffers");
    }
    LOGI("native decoder up in %.0f ms (%d part%s, %s buffers)", nowMs() - t0, nParts, nParts > 1 ? "s" : "",
         q->shared ? "HTP shared" : "CPU");
    return reinterpret_cast<jlong>(q);
}

// Prefill [rows] (n x hidden: all but the last prompt token), then greedy-decode from
// [last] until EOS, [maxNew] tokens, or a full context. Generated-token embeddings come
// from [embed] (vocab x hidden fp16, direct buffer). [listener].onPartial(int[]) gets the
// ids so far every ~150 ms and returns false to cancel. Returns the generated ids (EOS
// excluded), or null on failure / cancel.
extern "C" JNIEXPORT jintArray JNICALL
Java_com_anywhere_transcript_engine_QwenNative_nativeGenerate(
    JNIEnv* env, jobject, jlong handle, jfloatArray jRows, jint n, jfloatArray jLast,
    jobject jEmbed, jintArray jEos, jint maxNew, jobject listener) {
    auto* q = reinterpret_cast<Model*>(handle);
    if (!q) return nullptr;
    const OrtApi* api = q->api;
    const int H = q->hidden, D = q->hd, CTX = q->ctx, S = q->s, P = CTX - S, slots = CTX - 1;
    const auto* embed = static_cast<const uint16_t*>(env->GetDirectBufferAddress(jEmbed));
    if (!embed) { LOGE("embedding table is not a direct buffer"); return nullptr; }
    std::vector<int> eos(env->GetArrayLength(jEos));
    env->GetIntArrayRegion(jEos, 0, (jsize)eos.size(), eos.data());
    jclass lc = listener ? env->GetObjectClass(listener) : nullptr;
    jmethodID onPartial = lc ? env->GetMethodID(lc, "onPartial", "([I)Z") : nullptr;
    auto& parts = q->parts;
    Part& head = *parts.back();

    double t0 = nowMs();
    for (auto& t : parts)
        for (auto* b : t->kv) memset(b, 0, (size_t)q->kvh * slots * D * sizeof(float));

    // ---- prefill in S-token chunks ----
    std::vector<float> rows((size_t)n * H);
    env->GetFloatArrayRegion(jRows, 0, n * H, rows.data());
    int filled = 0;
    for (int st = 0; st < n; st += S) {
        const int cl = n - st < S ? n - st : S;
        float* in = parts[0]->pIn;
        memset(in, 0, (size_t)S * H * sizeof(float));
        memcpy(in, rows.data() + (size_t)st * H, (size_t)cl * H * sizeof(float));
        Part& p0 = *parts[0];
        for (int i = 0; i < S; i++) {
            int pos = st + i < CTX - 1 ? st + i : CTX - 1;
            memcpy(p0.pCos + (size_t)i * D, q->cosT.data() + (size_t)pos * D, D * sizeof(float));
            memcpy(p0.pSin + (size_t)i * D, q->sinT.data() + (size_t)pos * D, D * sizeof(float));
            float* row = p0.pMask + (size_t)i * CTX;
            for (int k = 0; k < CTX; k++) row[k] = NEG;
            for (int k = 0; k < filled; k++) row[k] = 0.f;
            for (int k = 0; k <= i; k++) row[P + k] = 0.f;
        }
        for (size_t pi = 0; pi < parts.size(); pi++) {
            Part& t = *parts[pi];
            if (pi > 0) {  // same positions and mask for every part
                memcpy(t.pCos, p0.pCos, (size_t)S * D * sizeof(float));
                memcpy(t.pSin, p0.pSin, (size_t)S * D * sizeof(float));
                memcpy(t.pMask, p0.pMask, (size_t)S * CTX * sizeof(float));
            }
            // pack the first P cache slots of each head (only `filled` of them are live)
            for (size_t j = 0; j < t.kvPast.size(); j++) {
                if (!t.kvPast[j]) continue;
                for (int h = 0; h < q->kvh; h++)
                    memcpy(t.kvPast[j] + (size_t)h * P * D, t.kv[j] + (size_t)h * slots * D, (size_t)filled * D * sizeof(float));
            }
            if (!check(api, api->RunWithBinding(t.pre.session, nullptr, t.pre.binding), "prefill")) return nullptr;
            for (size_t j = 0; j < t.kv.size(); j++) writeKv(q, t.kv[j], t.pNew[j], filled, cl, S);
            if (!t.last) memcpy(parts[pi + 1]->pIn, t.pHidden, (size_t)S * H * sizeof(float));
        }
        filled += cl;
    }
    double tPre = nowMs();

    // ---- greedy decode ----
    std::vector<jint> out;
    env->GetFloatArrayRegion(jLast, 0, H, parts[0]->dIn);
    for (auto& t : parts) {
        for (int k = 0; k < CTX; k++) t->dMask[k] = NEG;
        for (int k = 0; k < filled; k++) t->dMask[k] = 0.f;
        t->dMask[CTX - 1] = 0.f;
    }
    double lastPartial = 0;
    bool cancelled = false;
    while (filled < slots && (maxNew <= 0 || (int)out.size() < maxNew)) {
        for (size_t pi = 0; pi < parts.size(); pi++) {
            Part& t = *parts[pi];
            memcpy(t.dCos, q->cosT.data() + (size_t)filled * D, D * sizeof(float));
            memcpy(t.dSin, q->sinT.data() + (size_t)filled * D, D * sizeof(float));
            if (!check(api, api->RunWithBinding(t.dec.session, nullptr, t.dec.binding), "decode")) return nullptr;
            for (size_t j = 0; j < t.kv.size(); j++) writeKv(q, t.kv[j], t.dNew[j], filled, 1, 1);
            t.dMask[filled] = 0.f;
            if (!t.last) memcpy(parts[pi + 1]->dIn, t.dHidden, (size_t)H * sizeof(float));
        }
        const int tok = head.dTok[0];
        filled++;
        bool stop = false;
        for (int e : eos) stop |= tok == e;
        if (stop) break;
        out.push_back(tok);
        const uint16_t* er = embed + (size_t)tok * H;
        float* in = parts[0]->dIn;
        for (int i = 0; i < H; i++) in[i] = halfToFloat(er[i]);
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
Java_com_anywhere_transcript_engine_QwenNative_nativeRelease(JNIEnv*, jobject, jlong handle) {
    destroy(reinterpret_cast<Model*>(handle));
}
