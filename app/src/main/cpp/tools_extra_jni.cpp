#include <jni.h>

#include <cstddef>
#include <cstdint>

extern "C" {
struct SearchBuffer {
    std::uint8_t* data;
    std::size_t len;
};

void sx_search_free(std::uint8_t* data, std::size_t len);

int sx_estimate_tokens_u16(
    const std::uint16_t* text, std::size_t len, std::int32_t* out_tokens);

int sx_browser_page_result_u16(
    const std::uint16_t* addr, std::size_t addr_len,
    const std::uint16_t* title, std::size_t title_len,
    const std::uint16_t* resp, std::size_t resp_len,
    SearchBuffer* output);

int sx_plugin_decode_manifest_u16(
    const std::uint16_t* input, std::size_t len, SearchBuffer* output);

int sx_plugin_match_simple_hook_regex_u16(
    const std::uint16_t* pattern, std::size_t pattern_len,
    const std::uint16_t* args, std::size_t args_len);
}

namespace {
constexpr int kStatusOk = 0;
constexpr int kStatusRequestError = 2;
constexpr int kStatusFallback = 4;
constexpr std::size_t kMaxWireBytes = 16 * 1024 * 1024;
static_assert(sizeof(jchar) == sizeof(std::uint16_t));

struct RustResponse {
    SearchBuffer value{nullptr, 0};
    RustResponse() = default;
    RustResponse(const RustResponse&) = delete;
    RustResponse& operator=(const RustResponse&) = delete;
    ~RustResponse() {
        if (value.data != nullptr) sx_search_free(value.data, value.len);
    }
};

template <std::size_t StackUnits>
struct HybridUtf16 {
    JNIEnv* env = nullptr;
    jstring source = nullptr;
    jchar stack[StackUnits];
    const jchar* pinned = nullptr;
    const std::uint16_t* ptr = nullptr;
    std::size_t len = 0;
    bool ok = false;

    HybridUtf16(JNIEnv* e, jstring s, std::size_t maxUnits) : env(e), source(s) {
        if (s == nullptr || e->ExceptionCheck()) return;
        const jsize rawLen = e->GetStringLength(s);
        if (e->ExceptionCheck() || rawLen < 0) return;
        const auto count = static_cast<std::size_t>(rawLen);
        if (count > maxUnits) return;
        len = count;
        if (count == 0) {
            ptr = nullptr;
            ok = true;
            return;
        }
        if (count <= StackUnits) {
            e->GetStringRegion(s, 0, rawLen, stack);
            if (e->ExceptionCheck()) return;
            ptr = reinterpret_cast<const std::uint16_t*>(stack);
            ok = true;
            return;
        }
        pinned = e->GetStringChars(s, nullptr);
        if (pinned == nullptr || e->ExceptionCheck()) {
            if (pinned != nullptr) {
                e->ReleaseStringChars(s, pinned);
                pinned = nullptr;
            }
            return;
        }
        ptr = reinterpret_cast<const std::uint16_t*>(pinned);
        ok = true;
    }

    ~HybridUtf16() {
        if (pinned != nullptr) {
            env->ReleaseStringChars(source, pinned);
        }
    }

    HybridUtf16(const HybridUtf16&) = delete;
    HybridUtf16& operator=(const HybridUtf16&) = delete;
};

void setStatus(JNIEnv* env, jintArray outStatus, int status) {
    if (outStatus != nullptr && !env->ExceptionCheck() && env->GetArrayLength(outStatus) >= 1) {
        jint val = static_cast<jint>(status);
        env->SetIntArrayRegion(outStatus, 0, 1, &val);
    }
}

int deliverDirectBuffer(JNIEnv* env, jobject sink, const SearchBuffer& response) {
    if (sink == nullptr) return kStatusRequestError;
    if (response.data == nullptr || response.len == 0 || response.len > kMaxWireBytes) {
        return kStatusFallback;
    }
    jclass cls = env->GetObjectClass(sink);
    if (cls == nullptr || env->ExceptionCheck()) return kStatusFallback;
    const jmethodID accept = env->GetMethodID(cls, "accept", "(Ljava/nio/ByteBuffer;)V");
    env->DeleteLocalRef(cls);
    if (accept == nullptr || env->ExceptionCheck()) return kStatusFallback;

    jobject buffer = env->NewDirectByteBuffer(
        response.data, static_cast<jlong>(response.len));
    if (buffer == nullptr || env->ExceptionCheck()) return kStatusFallback;
    env->CallVoidMethod(sink, accept, buffer);
    env->DeleteLocalRef(buffer);
    if (env->ExceptionCheck()) return kStatusFallback;
    return kStatusOk;
}
}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_agent_NativeToolsExtraJni_nativeEstimateTokens(
    JNIEnv* env, jobject, jstring text, jintArray outStatus
) {
    setStatus(env, outStatus, kStatusFallback);
    HybridUtf16<2048> input(env, text, 8 * 1024 * 1024);
    if (!input.ok) return 0;
    std::int32_t tokens = 0;
    const int status = sx_estimate_tokens_u16(input.ptr, input.len, &tokens);
    setStatus(env, outStatus, status);
    return status == kStatusOk ? static_cast<jint>(tokens) : 0;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_agent_NativeToolsExtraJni_nativeBrowserPageResult(
    JNIEnv* env, jobject, jstring address, jstring title, jstring response, jintArray outStatus
) {
    setStatus(env, outStatus, kStatusFallback);
    HybridUtf16<256> addrBuf(env, address, 64 * 1024);
    if (!addrBuf.ok) return nullptr;
    HybridUtf16<256> titleBuf(env, title, 64 * 1024);
    if (!titleBuf.ok) return nullptr;
    HybridUtf16<2048> respBuf(env, response, 1024 * 1024);
    if (!respBuf.ok) return nullptr;

    RustResponse rust;
    const int status = sx_browser_page_result_u16(
        addrBuf.ptr, addrBuf.len,
        titleBuf.ptr, titleBuf.len,
        respBuf.ptr, respBuf.len,
        &rust.value);
    setStatus(env, outStatus, status);
    if (env->ExceptionCheck() || status != kStatusOk) return nullptr;
    if (rust.value.len > kMaxWireBytes || (rust.value.len > 0 && rust.value.data == nullptr)) {
        setStatus(env, outStatus, kStatusFallback);
        return nullptr;
    }
    const auto size = static_cast<jsize>(rust.value.len);
    jbyteArray out = env->NewByteArray(size);
    if (out == nullptr || env->ExceptionCheck()) return nullptr;
    if (size > 0) {
        env->SetByteArrayRegion(
            out, 0, size, reinterpret_cast<const jbyte*>(rust.value.data));
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(out);
            return nullptr;
        }
    }
    return out;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_agent_NativeToolsExtraJni_nativeDecodePluginManifest(
    JNIEnv* env, jobject, jstring manifestJson, jobject sink
) {
    if (sink == nullptr || env->ExceptionCheck()) return kStatusRequestError;
    HybridUtf16<2048> input(env, manifestJson, 4 * 1024 * 1024);
    if (!input.ok) return kStatusFallback;

    RustResponse rust;
    const int status = sx_plugin_decode_manifest_u16(input.ptr, input.len, &rust.value);
    if (status != kStatusOk) return status;
    return deliverDirectBuffer(env, sink, rust.value);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_agent_NativeToolsExtraJni_nativeMatchSimpleHookRegex(
    JNIEnv* env, jobject, jstring pattern, jstring args
) {
    HybridUtf16<256> patBuf(env, pattern, 1024);
    if (!patBuf.ok) return kStatusFallback;
    HybridUtf16<2048> argsBuf(env, args, 1024 * 1024);
    if (!argsBuf.ok) return kStatusFallback;
    return sx_plugin_match_simple_hook_regex_u16(
        patBuf.ptr, patBuf.len, argsBuf.ptr, argsBuf.len);
}
