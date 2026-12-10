#include <jni.h>

#include <cstddef>
#include <cstdint>

extern "C" {
struct SearchBuffer {
    std::uint8_t* data;
    std::size_t len;
};
int sx_live_metrics_probe_gpu(SearchBuffer* output);
int sx_live_metrics_sample(bool read_stat,
                           const std::uint8_t* gpu_busy_path, std::size_t gpu_busy_len,
                           const std::uint8_t* gpu_freq_path, std::size_t gpu_freq_len,
                           std::int64_t* out_values);
void sx_search_free(std::uint8_t* data, std::size_t len);
}

namespace {
constexpr jsize kMaxPathBytes = 1024;
constexpr std::size_t kMaxProbeBytes = 4096;

struct RustResponse {
    SearchBuffer value{nullptr, 0};
    RustResponse() = default;
    RustResponse(const RustResponse&) = delete;
    RustResponse& operator=(const RustResponse&) = delete;
    ~RustResponse() {
        if (value.data != nullptr) sx_search_free(value.data, value.len);
    }
};
}  // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeLiveMetricsJni_nativeProbeGpu(JNIEnv* env, jobject) {
    RustResponse response;
    if (sx_live_metrics_probe_gpu(&response.value) != 0) return nullptr;
    if (response.value.len < 12 || response.value.len > kMaxProbeBytes ||
        response.value.data == nullptr) {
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
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_suixing_agent_data_NativeLiveMetricsJni_nativeSample(
        JNIEnv* env, jobject, jboolean readStat, jbyteArray busyPathUtf8,
        jbyteArray freqPathUtf8, jlongArray outValues) {
    if (outValues == nullptr || env->GetArrayLength(outValues) < 6 || env->ExceptionCheck()) {
        return JNI_FALSE;
    }
    std::uint8_t busyBuf[kMaxPathBytes];
    std::size_t busyLen = 0;
    if (busyPathUtf8 != nullptr) {
        const jsize len = env->GetArrayLength(busyPathUtf8);
        if (env->ExceptionCheck() || len < 0 || len > kMaxPathBytes) return JNI_FALSE;
        if (len > 0) {
            env->GetByteArrayRegion(busyPathUtf8, 0, len, reinterpret_cast<jbyte*>(busyBuf));
            if (env->ExceptionCheck()) return JNI_FALSE;
            busyLen = static_cast<std::size_t>(len);
        }
    }
    std::uint8_t freqBuf[kMaxPathBytes];
    std::size_t freqLen = 0;
    if (freqPathUtf8 != nullptr) {
        const jsize len = env->GetArrayLength(freqPathUtf8);
        if (env->ExceptionCheck() || len < 0 || len > kMaxPathBytes) return JNI_FALSE;
        if (len > 0) {
            env->GetByteArrayRegion(freqPathUtf8, 0, len, reinterpret_cast<jbyte*>(freqBuf));
            if (env->ExceptionCheck()) return JNI_FALSE;
            freqLen = static_cast<std::size_t>(len);
        }
    }
    std::int64_t values[6] = {};
    const int status = sx_live_metrics_sample(
        readStat == JNI_TRUE,
        busyLen > 0 ? busyBuf : nullptr,
        busyLen,
        freqLen > 0 ? freqBuf : nullptr,
        freqLen,
        values);
    if (status != 0) return JNI_FALSE;
    env->SetLongArrayRegion(outValues, 0, 6, reinterpret_cast<const jlong*>(values));
    return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
}
