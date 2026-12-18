#include <jni.h>

#include <cstddef>
#include <cstdint>
#include <exception>
#include <new>
#include <vector>

extern "C" {
struct SearchBuffer {
    std::uint8_t* data;
    std::size_t len;
};
struct Utf16Buffer {
    std::uint16_t* data;
    std::size_t len;
};
int sx_ui_dump_parse(const std::uint16_t* xml, std::size_t len, SearchBuffer* output);
int sx_ui_focused_package(const std::uint16_t* dump, std::size_t len, SearchBuffer* output);
int sx_ui_dump_parse_file(const std::uint8_t* path, std::size_t path_len, SearchBuffer* output);
int sx_ui_dump_render_file_u16(const std::uint8_t* path, std::size_t path_len,
                               std::int32_t max_nodes, Utf16Buffer* output);
void sx_search_free(std::uint8_t* data, std::size_t len);
void sx_utf16_free(std::uint16_t* data, std::size_t len);
}

namespace {
constexpr jsize kMaxUnits = 4 * 1024 * 1024;
constexpr std::size_t kMaxResponseBytes = 16 * 1024 * 1024;
static_assert(sizeof(jchar) == sizeof(std::uint16_t));

void throwJava(JNIEnv* env, const char* type, const char* message) {
    if (env->ExceptionCheck()) return;
    jclass exception = env->FindClass(type);
    if (exception == nullptr) return;
    env->ThrowNew(exception, message);
    env->DeleteLocalRef(exception);
}

struct RustResponse {
    SearchBuffer value{nullptr, 0};
    RustResponse() = default;
    RustResponse(const RustResponse&) = delete;
    RustResponse& operator=(const RustResponse&) = delete;
    ~RustResponse() {
        if (value.data != nullptr) sx_search_free(value.data, value.len);
    }
};

struct RustUtf16Response {
    Utf16Buffer value{nullptr, 0};
    RustUtf16Response() = default;
    RustUtf16Response(const RustUtf16Response&) = delete;
    RustUtf16Response& operator=(const RustUtf16Response&) = delete;
    ~RustUtf16Response() {
        if (value.data != nullptr) sx_utf16_free(value.data, value.len);
    }
};

template <std::size_t StackCapacity>
struct HybridUtf16Input {
    JNIEnv* env;
    jstring source;
    jchar stack[StackCapacity];
    const jchar* pinned = nullptr;
    const jchar* dataPtr = nullptr;
    std::size_t count = 0;

    HybridUtf16Input(JNIEnv* e, jstring s, jsize length) : env(e), source(s), count(static_cast<std::size_t>(length)) {
        if (length <= 0) {
            count = 0;
            return;
        }
        if (count <= StackCapacity) {
            e->GetStringRegion(s, 0, length, stack);
            if (!e->ExceptionCheck()) dataPtr = stack;
        } else {
            pinned = e->GetStringChars(s, nullptr);
            if (!e->ExceptionCheck()) dataPtr = pinned;
        }
    }
    ~HybridUtf16Input() {
        if (pinned != nullptr) env->ReleaseStringChars(source, pinned);
    }
    HybridUtf16Input(const HybridUtf16Input&) = delete;
    HybridUtf16Input& operator=(const HybridUtf16Input&) = delete;
};

template <std::size_t StackCapacity>
struct SmallByteInput {
    std::uint8_t stack[StackCapacity];
    std::vector<std::uint8_t> heap;
    const std::uint8_t* dataPtr = nullptr;
    std::size_t count = 0;

    SmallByteInput(JNIEnv* env, jbyteArray array, jsize length)
        : count(length > 0 ? static_cast<std::size_t>(length) : 0) {
        if (length <= 0) return;
        std::uint8_t* dst = stack;
        if (count > StackCapacity) {
            heap.resize(count);
            dst = heap.data();
        }
        env->GetByteArrayRegion(array, 0, length, reinterpret_cast<jbyte*>(dst));
        if (!env->ExceptionCheck()) dataPtr = dst;
    }
    SmallByteInput(const SmallByteInput&) = delete;
    SmallByteInput& operator=(const SmallByteInput&) = delete;
};

jbyteArray runUtf16(
        JNIEnv* env, jstring input,
        int (*fn)(const std::uint16_t*, std::size_t, SearchBuffer*),
        const char* errorMessage) {
    if (input == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null UI dump input.");
        return nullptr;
    }
    const jsize length = env->GetStringLength(input);
    if (env->ExceptionCheck() || length < 0 || length > kMaxUnits) return nullptr;
    try {
        HybridUtf16Input<2048> units(env, input, length);
        if (env->ExceptionCheck() || (units.count > 0 && units.dataPtr == nullptr)) return nullptr;
        RustResponse response;
        const int status = fn(reinterpret_cast<const std::uint16_t*>(units.dataPtr), units.count, &response.value);
        if (status == 4) return nullptr;
        if (status != 0) {
            throwJava(env, "java/io/IOException", status == 3 ? "Native UI dump core panicked." : errorMessage);
            return nullptr;
        }
        if (response.value.data == nullptr || response.value.len < 8 || response.value.len > kMaxResponseBytes) {
            throwJava(env, "java/io/IOException", errorMessage);
            return nullptr;
        }
        const auto size = static_cast<jsize>(response.value.len);
        jbyteArray result = env->NewByteArray(size);
        if (result == nullptr || env->ExceptionCheck()) return nullptr;
        env->SetByteArrayRegion(result, 0, size, reinterpret_cast<const jbyte*>(response.value.data));
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(result);
            return nullptr;
        }
        return result;
    } catch (const std::bad_alloc&) {
        throwJava(env, "java/lang/OutOfMemoryError", "Unable to allocate UI dump buffer.");
    } catch (const std::exception&) {
        throwJava(env, "java/io/IOException", errorMessage);
    } catch (...) {
        throwJava(env, "java/io/IOException", errorMessage);
    }
    return nullptr;
}
}  // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_tools_NativeUiDumpJni_nativeParse(JNIEnv* env, jobject, jstring xml) {
    return runUtf16(env, xml, sx_ui_dump_parse, "Invalid native UI dump parse response.");
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_tools_NativeUiDumpJni_nativeFocusedPackage(JNIEnv* env, jobject, jstring dump) {
    return runUtf16(env, dump, sx_ui_focused_package, "Invalid native focused package response.");
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_tools_NativeUiDumpJni_nativeParseFile(
        JNIEnv* env, jobject, jbyteArray pathBytes, jintArray outStatus) {
    if (pathBytes == nullptr || outStatus == nullptr || env->ExceptionCheck()) return nullptr;
    const jsize pathLen = env->GetArrayLength(pathBytes);
    const jsize statusLen = env->GetArrayLength(outStatus);
    if (env->ExceptionCheck() || pathLen <= 0 || pathLen > 16384 || statusLen < 1) return nullptr;
    try {
        SmallByteInput<512> path(env, pathBytes, pathLen);
        if (path.dataPtr == nullptr || env->ExceptionCheck()) return nullptr;
        RustResponse response;
        const int status = sx_ui_dump_parse_file(
                path.dataPtr,
                path.count,
                &response.value);
        jint statusVal = status;
        env->SetIntArrayRegion(outStatus, 0, 1, &statusVal);
        if (env->ExceptionCheck() || status != 0) return nullptr;
        if (response.value.data == nullptr || response.value.len < 8 ||
            response.value.len > kMaxResponseBytes) {
            jint fallback = 4;
            env->SetIntArrayRegion(outStatus, 0, 1, &fallback);
            return nullptr;
        }
        const auto size = static_cast<jsize>(response.value.len);
        jbyteArray result = env->NewByteArray(size);
        if (result == nullptr || env->ExceptionCheck()) return nullptr;
        env->SetByteArrayRegion(result, 0, size,
                                reinterpret_cast<const jbyte*>(response.value.data));
        return env->ExceptionCheck() ? nullptr : result;
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_suixing_agent_tools_NativeUiDumpJni_nativeRenderFile(
        JNIEnv* env, jobject, jbyteArray pathBytes, jint maxNodes, jintArray outStatus) {
    if (pathBytes == nullptr || outStatus == nullptr || maxNodes <= 0 || env->ExceptionCheck()) {
        return nullptr;
    }
    const jsize pathLen = env->GetArrayLength(pathBytes);
    const jsize statusLen = env->GetArrayLength(outStatus);
    if (env->ExceptionCheck() || pathLen <= 0 || pathLen > 16384 || statusLen < 1) return nullptr;
    try {
        SmallByteInput<512> path(env, pathBytes, pathLen);
        if (path.dataPtr == nullptr || env->ExceptionCheck()) return nullptr;
        RustUtf16Response response;
        const int status = sx_ui_dump_render_file_u16(
                path.dataPtr,
                path.count,
                maxNodes,
                &response.value);
        jint statusVal = status;
        env->SetIntArrayRegion(outStatus, 0, 1, &statusVal);
        if (env->ExceptionCheck() || status != 0) return nullptr;
        if (response.value.len > kMaxResponseBytes / 2 ||
            (response.value.len > 0 && response.value.data == nullptr)) {
            jint fallback = 4;
            env->SetIntArrayRegion(outStatus, 0, 1, &fallback);
            return nullptr;
        }
        if (response.value.len == 0) {
            static const jchar kEmpty = 0;
            return env->NewString(&kEmpty, 0);
        }
        return env->NewString(
                reinterpret_cast<const jchar*>(response.value.data),
                static_cast<jsize>(response.value.len));
    } catch (...) {
        return nullptr;
    }
}
