#include <jni.h>

#include <cstddef>
#include <cstdint>

extern "C" {
struct SearchBuffer {
    std::uint8_t* data;
    std::size_t len;
};
int sx_job_log_last_line(
        const std::uint8_t* path_utf8, std::size_t path_len,
        std::uint32_t window_bytes, std::uint32_t max_units, SearchBuffer* output);
int sx_job_log_tail(
        const std::uint8_t* path_utf8, std::size_t path_len,
        std::uint32_t tail_lines, std::uint32_t max_read_bytes, SearchBuffer* output);
void sx_search_free(std::uint8_t* data, std::size_t len);
}

namespace {
constexpr jsize kMaxPathBytes = 4096;
constexpr std::size_t kMaxResponseBytes = 4 * 1024 * 1024;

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
    jbyteArray out = env->NewByteArray(size);
    if (out == nullptr || env->ExceptionCheck()) return nullptr;
    if (size > 0) {
        env->SetByteArrayRegion(
                out, 0, size, reinterpret_cast<const jbyte*>(response.value.data));
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(out);
            return nullptr;
        }
    }
    return out;
}
}  // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeJobLogJni_nativeLastLine(
        JNIEnv* env, jobject, jbyteArray pathUtf8, jint windowBytes, jint maxUnits) {
    if (pathUtf8 == nullptr || windowBytes <= 0 || maxUnits < 0) return nullptr;
    const jsize pathLen = env->GetArrayLength(pathUtf8);
    if (env->ExceptionCheck() || pathLen <= 0 || pathLen > kMaxPathBytes) return nullptr;
    try {
        std::uint8_t pathBuf[kMaxPathBytes];
        env->GetByteArrayRegion(pathUtf8, 0, pathLen, reinterpret_cast<jbyte*>(pathBuf));
        if (env->ExceptionCheck()) return nullptr;
        RustResponse response;
        const int status = sx_job_log_last_line(
                pathBuf,
                static_cast<std::size_t>(pathLen),
                static_cast<std::uint32_t>(windowBytes),
                static_cast<std::uint32_t>(maxUnits),
                &response.value);
        if (status != 0) return nullptr;
        return copyResponse(env, response);
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeJobLogJni_nativeTail(
        JNIEnv* env, jobject, jbyteArray pathUtf8, jint tailLines, jint maxReadBytes) {
    if (pathUtf8 == nullptr || tailLines <= 0 || maxReadBytes <= 0) return nullptr;
    const jsize pathLen = env->GetArrayLength(pathUtf8);
    if (env->ExceptionCheck() || pathLen <= 0 || pathLen > kMaxPathBytes) return nullptr;
    try {
        std::uint8_t pathBuf[kMaxPathBytes];
        env->GetByteArrayRegion(pathUtf8, 0, pathLen, reinterpret_cast<jbyte*>(pathBuf));
        if (env->ExceptionCheck()) return nullptr;
        RustResponse response;
        const int status = sx_job_log_tail(
                pathBuf,
                static_cast<std::size_t>(pathLen),
                static_cast<std::uint32_t>(tailLines),
                static_cast<std::uint32_t>(maxReadBytes),
                &response.value);
        if (status != 0) return nullptr;
        return copyResponse(env, response);
    } catch (...) {
        return nullptr;
    }
}
