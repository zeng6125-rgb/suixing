#include <jni.h>

#include <cstddef>
#include <cstdint>
#include <exception>
#include <new>

extern "C" {
struct SearchBuffer {
    std::uint8_t* data;
    std::size_t len;
};
int sx_file_list_dir(std::uint64_t id, const std::uint8_t* dir_path, std::size_t dir_len,
                     bool allow_native_sort, SearchBuffer* output);
int sx_file_list_tool_dir(std::uint64_t id, const std::uint8_t* dir_path, std::size_t dir_len,
                          const std::uint8_t* pattern, std::size_t pattern_len,
                          bool include_hidden, std::uint32_t limit, SearchBuffer* output);
int sx_file_suggest_top(std::uint64_t id, const std::uint8_t* dir_path, std::size_t dir_len,
                        const std::uint8_t* query, std::size_t query_len, std::uint32_t limit,
                        SearchBuffer* output);
void sx_search_free(std::uint8_t* data, std::size_t len);
}

namespace {
constexpr jsize kMaxPathBytes = 4096;
constexpr jsize kMaxQueryBytes = 4096;
constexpr std::size_t kMaxResponseBytes = 32 * 1024 * 1024;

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

jbyteArray copyResponse(JNIEnv* env, const RustResponse& response) {
    if (response.value.len > kMaxResponseBytes ||
        (response.value.len > 0 && response.value.data == nullptr)) {
        return nullptr;
    }
    const auto size = static_cast<jsize>(response.value.len);
    jbyteArray result = env->NewByteArray(size);
    if (result == nullptr || env->ExceptionCheck()) return nullptr;
    if (size > 0) {
        env->SetByteArrayRegion(result, 0, size,
                                reinterpret_cast<const jbyte*>(response.value.data));
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(result);
            return nullptr;
        }
    }
    return result;
}
}  // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_ui_files_NativeFileListJni_nativeListDirectory(
        JNIEnv* env, jobject, jlong handle, jbyteArray dirUtf8, jboolean allowNativeSort) {
    if (handle <= 0 || dirUtf8 == nullptr) return nullptr;
    const jsize dirLen = env->GetArrayLength(dirUtf8);
    if (env->ExceptionCheck() || dirLen <= 0 || dirLen > kMaxPathBytes) return nullptr;
    try {
        std::uint8_t pathBuf[kMaxPathBytes];
        env->GetByteArrayRegion(dirUtf8, 0, dirLen, reinterpret_cast<jbyte*>(pathBuf));
        if (env->ExceptionCheck()) return nullptr;
        RustResponse response;
        const int status = sx_file_list_dir(
            static_cast<std::uint64_t>(handle),
            pathBuf,
            static_cast<std::size_t>(dirLen),
            allowNativeSort == JNI_TRUE,
            &response.value);
        if (status == 1) {
            throwJava(env, "java/util/concurrent/CancellationException", "Native directory listing cancelled.");
            return nullptr;
        }
        if (status != 0) return nullptr;
        return copyResponse(env, response);
    } catch (const std::bad_alloc&) {
        throwJava(env, "java/lang/OutOfMemoryError", "Unable to allocate directory listing buffer.");
    } catch (...) {
        return nullptr;
    }
    return nullptr;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_ui_files_NativeFileListJni_nativeSuggestTop(
        JNIEnv* env, jobject, jlong handle, jbyteArray dirUtf8, jbyteArray queryUtf8, jint limit) {
    if (handle <= 0 || dirUtf8 == nullptr || queryUtf8 == nullptr || limit <= 0 || limit > 256) {
        return nullptr;
    }
    const jsize dirLen = env->GetArrayLength(dirUtf8);
    if (env->ExceptionCheck() || dirLen <= 0 || dirLen > kMaxPathBytes) return nullptr;
    const jsize queryLen = env->GetArrayLength(queryUtf8);
    if (env->ExceptionCheck() || queryLen < 0 || queryLen > kMaxQueryBytes) return nullptr;
    try {
        std::uint8_t pathBuf[kMaxPathBytes];
        env->GetByteArrayRegion(dirUtf8, 0, dirLen, reinterpret_cast<jbyte*>(pathBuf));
        if (env->ExceptionCheck()) return nullptr;
        std::uint8_t queryBuf[kMaxQueryBytes];
        if (queryLen > 0) {
            env->GetByteArrayRegion(queryUtf8, 0, queryLen, reinterpret_cast<jbyte*>(queryBuf));
            if (env->ExceptionCheck()) return nullptr;
        }
        RustResponse response;
        const int status = sx_file_suggest_top(
            static_cast<std::uint64_t>(handle),
            pathBuf,
            static_cast<std::size_t>(dirLen),
            queryLen > 0 ? queryBuf : nullptr,
            static_cast<std::size_t>(queryLen),
            static_cast<std::uint32_t>(limit),
            &response.value);
        if (status == 1) {
            throwJava(env, "java/util/concurrent/CancellationException", "Native file suggestion cancelled.");
            return nullptr;
        }
        if (status != 0) return nullptr;
        return copyResponse(env, response);
    } catch (const std::bad_alloc&) {
        throwJava(env, "java/lang/OutOfMemoryError", "Unable to allocate file suggestion buffer.");
    } catch (...) {
        return nullptr;
    }
    return nullptr;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_ui_files_NativeFileListJni_nativeListToolDirectory(
        JNIEnv* env, jobject, jlong handle, jbyteArray dirUtf8, jbyteArray patternUtf8,
        jboolean includeHidden, jint limit) {
    if (handle <= 0 || dirUtf8 == nullptr || limit <= 0 || limit > 1000) return nullptr;
    const jsize dirLen = env->GetArrayLength(dirUtf8);
    if (env->ExceptionCheck() || dirLen <= 0 || dirLen > kMaxPathBytes) return nullptr;
    const jsize patLen = patternUtf8 == nullptr ? 0 : env->GetArrayLength(patternUtf8);
    if (env->ExceptionCheck() || patLen < 0 || patLen > kMaxQueryBytes) return nullptr;
    try {
        std::uint8_t pathBuf[kMaxPathBytes];
        env->GetByteArrayRegion(dirUtf8, 0, dirLen, reinterpret_cast<jbyte*>(pathBuf));
        if (env->ExceptionCheck()) return nullptr;
        std::uint8_t patBuf[kMaxQueryBytes];
        if (patLen > 0) {
            env->GetByteArrayRegion(patternUtf8, 0, patLen, reinterpret_cast<jbyte*>(patBuf));
            if (env->ExceptionCheck()) return nullptr;
        }
        RustResponse response;
        const int status = sx_file_list_tool_dir(
            static_cast<std::uint64_t>(handle),
            pathBuf,
            static_cast<std::size_t>(dirLen),
            patLen > 0 ? patBuf : nullptr,
            static_cast<std::size_t>(patLen),
            includeHidden == JNI_TRUE,
            static_cast<std::uint32_t>(limit),
            &response.value);
        if (status == 1) {
            throwJava(env, "java/util/concurrent/CancellationException", "Native tool directory listing cancelled.");
            return nullptr;
        }
        if (status != 0) return nullptr;
        return copyResponse(env, response);
    } catch (const std::bad_alloc&) {
        throwJava(env, "java/lang/OutOfMemoryError", "Unable to allocate tool directory listing buffer.");
    } catch (...) {
        return nullptr;
    }
    return nullptr;
}
