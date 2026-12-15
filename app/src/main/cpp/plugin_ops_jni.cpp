#include <jni.h>

#include <cstddef>
#include <cstdint>
#include <vector>

extern "C" {
struct SearchBuffer {
    std::uint8_t* data;
    std::size_t len;
};
int sx_plugin_scan_command(const std::uint16_t* input, std::size_t len, SearchBuffer* output);
int sx_plugin_extract_template_vars(const std::uint16_t* input, std::size_t len, SearchBuffer* output);
int sx_plugin_render_template(
    const std::uint16_t* template_ptr,
    std::size_t template_len,
    const std::uint8_t* packed_vars,
    std::size_t packed_vars_len,
    int mode,
    SearchBuffer* output);
void sx_search_free(std::uint8_t* data, std::size_t len);
int sx_plugin_is_official_id(const std::uint16_t* units, std::size_t len);
int sx_plugin_is_valid_tool_name(const std::uint16_t* units, std::size_t len);
int sx_plugin_is_valid_env_name(const std::uint16_t* units, std::size_t len);
int sx_plugin_is_allowed_http_url(const std::uint16_t* units, std::size_t len);
int sx_plugin_infer_risk(bool needs_root, const std::uint16_t* exec_type, std::size_t exec_type_len,
                         const std::uint16_t* method, std::size_t method_len,
                         bool has_declared, const std::uint16_t* declared, std::size_t declared_len);
int sx_plugin_transform_text(const std::uint16_t* input, std::size_t len, int mode, SearchBuffer* output);
int sx_plugin_is_inside_json_string(const std::uint16_t* input, std::size_t len, std::size_t index);
int sx_plugin_shape_pick(const std::uint16_t* raw, std::size_t raw_len,
                         const std::uint16_t* path, std::size_t path_len,
                         std::size_t max_chars, SearchBuffer* output);
int sx_plugin_shape_bytes(const std::uint8_t* raw, std::size_t raw_len,
                          int code, std::uint8_t ok,
                          std::uint8_t has_pick, const std::uint16_t* pick, std::size_t pick_len,
                          std::size_t max_chars, SearchBuffer* output);
}

namespace {
constexpr jsize kMaxInputUnits = 4 * 1024 * 1024;
constexpr jsize kMaxRawHttpBytes = 4 * 1024 * 1024;
constexpr jsize kMaxPackedBytes = 8 * 1024 * 1024;
constexpr std::size_t kMaxOutputBytes = 16 * 1024 * 1024;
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

void setStatus(JNIEnv* env, jintArray outStatus, int status) {
    if (outStatus != nullptr && env->GetArrayLength(outStatus) >= 1 && !env->ExceptionCheck()) {
        jint val = status;
        env->SetIntArrayRegion(outStatus, 0, 1, &val);
    }
}

template <std::size_t StackCap>
bool loadUtf16(JNIEnv* env, jstring str, jchar (&stack)[StackCap], std::vector<jchar>& heap,
               const std::uint16_t*& outPtr, std::size_t& outLen) {
    if (str == nullptr || env->ExceptionCheck()) return false;
    const jsize length = env->GetStringLength(str);
    if (env->ExceptionCheck() || length < 0 || length > kMaxInputUnits) return false;
    outLen = static_cast<std::size_t>(length);
    if (outLen == 0) {
        outPtr = reinterpret_cast<const std::uint16_t*>(stack);
        return true;
    }
    jchar* dst = stack;
    if (outLen > StackCap) {
        heap.resize(outLen);
        dst = heap.data();
    }
    env->GetStringRegion(str, 0, length, dst);
    if (env->ExceptionCheck()) return false;
    outPtr = reinterpret_cast<const std::uint16_t*>(dst);
    return true;
}

jbyteArray finishByteOutput(JNIEnv* env, int status, RustResponse& response, jintArray outStatus) {
    setStatus(env, outStatus, status);
    if (env->ExceptionCheck() || status != 0) return nullptr;
    if (response.value.len > kMaxOutputBytes ||
        (response.value.len > 0 && response.value.data == nullptr)) {
        setStatus(env, outStatus, 4);
        return nullptr;
    }
    const jsize len = static_cast<jsize>(response.value.len);
    jbyteArray out = env->NewByteArray(len);
    if (out == nullptr || env->ExceptionCheck()) return nullptr;
    if (len > 0) {
        env->SetByteArrayRegion(out, 0, len, reinterpret_cast<const jbyte*>(response.value.data));
        if (env->ExceptionCheck()) return nullptr;
    }
    return out;
}
}  // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_plugins_NativePluginOpsJni_nativeScanCommand(
        JNIEnv* env, jobject, jstring command, jintArray outStatus) {
    setStatus(env, outStatus, 4);
    try {
        jchar stack[1024];
        std::vector<jchar> heap;
        const std::uint16_t* ptr = nullptr;
        std::size_t len = 0;
        if (!loadUtf16(env, command, stack, heap, ptr, len)) return nullptr;
        RustResponse response;
        const int status = sx_plugin_scan_command(ptr, len, &response.value);
        return finishByteOutput(env, status, response, outStatus);
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_plugins_NativePluginOpsJni_nativeExtractTemplateVars(
        JNIEnv* env, jobject, jstring text, jintArray outStatus) {
    setStatus(env, outStatus, 4);
    try {
        jchar stack[1024];
        std::vector<jchar> heap;
        const std::uint16_t* ptr = nullptr;
        std::size_t len = 0;
        if (!loadUtf16(env, text, stack, heap, ptr, len)) return nullptr;
        RustResponse response;
        const int status = sx_plugin_extract_template_vars(ptr, len, &response.value);
        return finishByteOutput(env, status, response, outStatus);
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_plugins_NativePluginOpsJni_nativeRenderTemplate(
        JNIEnv* env, jobject, jstring tmpl, jbyteArray packedVars, jint mode, jintArray outStatus) {
    setStatus(env, outStatus, 4);
    if (packedVars == nullptr || env->ExceptionCheck()) return nullptr;
    const jsize varsLen = env->GetArrayLength(packedVars);
    if (env->ExceptionCheck() || varsLen < 0 || varsLen > kMaxPackedBytes) return nullptr;
    try {
        jchar stack[1024];
        std::vector<jchar> heap;
        const std::uint16_t* ptr = nullptr;
        std::size_t len = 0;
        if (!loadUtf16(env, tmpl, stack, heap, ptr, len)) return nullptr;

        jbyte varsStack[2048];
        std::vector<jbyte> varsHeap;
        jbyte* varsPtr = varsStack;
        if (varsLen > 2048) {
            varsHeap.resize(static_cast<std::size_t>(varsLen));
            varsPtr = varsHeap.data();
        }
        if (varsLen > 0) {
            env->GetByteArrayRegion(packedVars, 0, varsLen, varsPtr);
            if (env->ExceptionCheck()) return nullptr;
        }
        RustResponse response;
        const int status = sx_plugin_render_template(
                ptr,
                len,
                reinterpret_cast<const std::uint8_t*>(varsPtr),
                static_cast<std::size_t>(varsLen),
                static_cast<int>(mode),
                &response.value);
        return finishByteOutput(env, status, response, outStatus);
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_plugins_NativePluginOpsJni_nativeIsOfficialId(
        JNIEnv* env, jobject, jstring id) {
    if (id == nullptr) return -2;
    jchar stack[128];
    std::vector<jchar> heap;
    const std::uint16_t* ptr = nullptr;
    std::size_t len = 0;
    if (!loadUtf16(env, id, stack, heap, ptr, len)) return -1;
    const int status = sx_plugin_is_official_id(ptr, len);
    return status >= 0 ? static_cast<jint>(status) : -1;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_plugins_NativePluginOpsJni_nativeIsValidToolName(
        JNIEnv* env, jobject, jstring name) {
    if (name == nullptr) return -2;
    jchar stack[128];
    std::vector<jchar> heap;
    const std::uint16_t* ptr = nullptr;
    std::size_t len = 0;
    if (!loadUtf16(env, name, stack, heap, ptr, len)) return -1;
    const int status = sx_plugin_is_valid_tool_name(ptr, len);
    return status >= 0 ? static_cast<jint>(status) : -1;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_plugins_NativePluginOpsJni_nativeIsValidEnvName(
        JNIEnv* env, jobject, jstring name) {
    if (name == nullptr) return -2;
    jchar stack[128];
    std::vector<jchar> heap;
    const std::uint16_t* ptr = nullptr;
    std::size_t len = 0;
    if (!loadUtf16(env, name, stack, heap, ptr, len)) return -1;
    const int status = sx_plugin_is_valid_env_name(ptr, len);
    return status >= 0 ? static_cast<jint>(status) : -1;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_plugins_NativePluginOpsJni_nativeIsAllowedHttpUrl(
        JNIEnv* env, jobject, jstring url) {
    if (url == nullptr) return -2;
    jchar stack[512];
    std::vector<jchar> heap;
    const std::uint16_t* ptr = nullptr;
    std::size_t len = 0;
    if (!loadUtf16(env, url, stack, heap, ptr, len)) return -1;
    const int status = sx_plugin_is_allowed_http_url(ptr, len);
    return status >= 0 ? static_cast<jint>(status) : -1;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_plugins_NativePluginOpsJni_nativeInferRisk(
        JNIEnv* env, jobject, jboolean needsRoot, jstring execType, jstring method, jstring declaredRisk) {
    if (execType == nullptr) return -2;
    jchar etStack[32], mStack[32], dStack[32];
    std::vector<jchar> etHeap, mHeap, dHeap;
    const std::uint16_t* etPtr = nullptr;
    std::size_t etLen = 0;
    if (!loadUtf16(env, execType, etStack, etHeap, etPtr, etLen)) return -1;

    const std::uint16_t* mPtr = nullptr;
    std::size_t mLen = 0;
    if (method != nullptr && !loadUtf16(env, method, mStack, mHeap, mPtr, mLen)) return -1;

    const bool hasDeclared = (declaredRisk != nullptr);
    const std::uint16_t* dPtr = nullptr;
    std::size_t dLen = 0;
    if (hasDeclared && !loadUtf16(env, declaredRisk, dStack, dHeap, dPtr, dLen)) return -1;

    const int status = sx_plugin_infer_risk(
        needsRoot == JNI_TRUE, etPtr, etLen, mPtr, mLen, hasDeclared, dPtr, dLen);
    return status >= 1 ? static_cast<jint>(status) : -1;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_plugins_NativePluginOpsJni_nativeTransformText(
        JNIEnv* env, jobject, jstring value, jint mode, jintArray outStatus) {
    setStatus(env, outStatus, 4);
    try {
        jchar stack[512];
        std::vector<jchar> heap;
        const std::uint16_t* ptr = nullptr;
        std::size_t len = 0;
        if (!loadUtf16(env, value, stack, heap, ptr, len)) return nullptr;
        RustResponse response;
        const int status = sx_plugin_transform_text(ptr, len, static_cast<int>(mode), &response.value);
        if (status == 5) {
            setStatus(env, outStatus, 5);
            return nullptr;
        }
        return finishByteOutput(env, status, response, outStatus);
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_plugins_NativePluginOpsJni_nativeIsInsideJsonString(
        JNIEnv* env, jobject, jstring text, jint index) {
    if (text == nullptr) return -2;
    if (index <= 0) return 0;
    try {
        jchar stack[1024];
        std::vector<jchar> heap;
        const std::uint16_t* ptr = nullptr;
        std::size_t len = 0;
        if (!loadUtf16(env, text, stack, heap, ptr, len)) return -1;
        const int status = sx_plugin_is_inside_json_string(
            ptr, len, static_cast<std::size_t>(index));
        return status >= 0 ? static_cast<jint>(status) : -1;
    } catch (...) {
        return -1;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_plugins_NativePluginOpsJni_nativeShapePick(
        JNIEnv* env, jobject, jstring raw, jstring path, jint maxChars, jintArray outStatus) {
    setStatus(env, outStatus, 4);
    if (raw == nullptr || path == nullptr || maxChars < 0) return nullptr;
    try {
        jchar rawStack[2048], pathStack[256];
        std::vector<jchar> rawHeap, pathHeap;
        const std::uint16_t* rawPtr = nullptr;
        const std::uint16_t* pathPtr = nullptr;
        std::size_t rawLen = 0;
        std::size_t pathLen = 0;
        if (!loadUtf16(env, raw, rawStack, rawHeap, rawPtr, rawLen)) return nullptr;
        if (!loadUtf16(env, path, pathStack, pathHeap, pathPtr, pathLen)) return nullptr;
        RustResponse response;
        const int status = sx_plugin_shape_pick(
            rawPtr, rawLen, pathPtr, pathLen, static_cast<std::size_t>(maxChars), &response.value);
        return finishByteOutput(env, status, response, outStatus);
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_plugins_NativePluginOpsJni_nativeShapeBytes(
        JNIEnv* env, jobject, jbyteArray raw, jint rawLen, jint code, jboolean ok,
        jstring pick, jint maxChars, jintArray outStatus) {
    setStatus(env, outStatus, 4);
    if (raw == nullptr || rawLen < 0 || rawLen > kMaxRawHttpBytes || maxChars < 0 || env->ExceptionCheck()) {
        return nullptr;
    }
    const jsize arrLen = env->GetArrayLength(raw);
    if (env->ExceptionCheck() || rawLen > arrLen) return nullptr;
    try {
        jbyte rawStack[8192];
        std::vector<jbyte> rawHeap;
        jbyte* rawPtr = rawStack;
        if (rawLen > 8192) {
            rawHeap.resize(static_cast<std::size_t>(rawLen));
            rawPtr = rawHeap.data();
        }
        if (rawLen > 0) {
            env->GetByteArrayRegion(raw, 0, rawLen, rawPtr);
            if (env->ExceptionCheck()) return nullptr;
        }

        jchar pickStack[256];
        std::vector<jchar> pickHeap;
        const bool hasPick = (pick != nullptr);
        const std::uint16_t* pickPtr = nullptr;
        std::size_t pickLen = 0;
        if (hasPick && !loadUtf16(env, pick, pickStack, pickHeap, pickPtr, pickLen)) return nullptr;

        RustResponse response;
        const int status = sx_plugin_shape_bytes(
            reinterpret_cast<const std::uint8_t*>(rawPtr),
            static_cast<std::size_t>(rawLen),
            static_cast<int>(code),
            ok == JNI_TRUE ? 1 : 0,
            hasPick ? 1 : 0,
            pickPtr,
            pickLen,
            static_cast<std::size_t>(maxChars),
            &response.value);
        setStatus(env, outStatus, status);
        if (env->ExceptionCheck() || (status != 0 && status != 12)) return nullptr;
        if (response.value.len > kMaxOutputBytes ||
            (response.value.len > 0 && response.value.data == nullptr)) {
            setStatus(env, outStatus, 4);
            return nullptr;
        }
        const jsize outLen = static_cast<jsize>(response.value.len);
        jbyteArray out = env->NewByteArray(outLen);
        if (out == nullptr || env->ExceptionCheck()) return nullptr;
        if (outLen > 0) {
            env->SetByteArrayRegion(out, 0, outLen, reinterpret_cast<const jbyte*>(response.value.data));
            if (env->ExceptionCheck()) return nullptr;
        }
        return out;
    } catch (...) {
        return nullptr;
    }
}
