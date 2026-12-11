#include <jni.h>

#include <cstddef>
#include <cstdint>
#include <vector>

extern "C" {
struct SearchBuffer {
    std::uint8_t* data;
    std::size_t len;
};

int sx_mcp_classify_rpc_line(
    const std::uint16_t* input, std::size_t len,
    std::int32_t* out_action, std::int64_t* out_id,
    SearchBuffer* output);
int sx_mcp_match_http_response(
    const std::uint16_t* input, std::size_t len,
    std::int64_t expected_id, std::int32_t* out_action);
int sx_tool_preview_redact_text(
    const std::uint16_t* input, std::size_t len,
    bool require_non_lenient_json, SearchBuffer* output);
int sx_dictation_process_pcm_chunk(
    const std::int16_t* samples, std::size_t count,
    std::uint8_t* out_le, double* out_rms, float* out_level);
int sx_dictation_wav_header(
    std::uint32_t sample_rate, std::uint16_t channels,
    std::uint16_t bits_per_sample, std::uint32_t data_bytes,
    std::uint8_t* out_header);
int sx_dictation_extract_text(
    const std::uint16_t* input, std::size_t len,
    SearchBuffer* output);
int sx_base64_encode_no_wrap(
    const std::uint8_t* input, std::size_t len,
    SearchBuffer* output);
int sx_virtual_screen_status_json(
    bool running, std::int32_t display_id, std::int32_t width, std::int32_t height,
    bool preview_visible, bool has_frame, bool root_available,
    bool has_warning, const std::uint16_t* warning, std::size_t warning_len,
    SearchBuffer* output);
void sx_search_free(std::uint8_t* data, std::size_t len);
}

namespace {
constexpr jsize kMaxRpcUnits = 1024 * 1024;
constexpr jsize kMaxPreviewUnits = 4 * 1024 * 1024;
constexpr jsize kMaxPcmSamples = 1024 * 1024;
constexpr jsize kMaxBase64InputBytes = 16 * 1024 * 1024;
constexpr jsize kMaxWarningUnits = 64 * 1024;
constexpr std::size_t kMaxOutputBytes = 24 * 1024 * 1024;
constexpr std::size_t kStackUtf16Cap = 2048;

static_assert(sizeof(jchar) == sizeof(std::uint16_t));
static_assert(sizeof(jshort) == sizeof(std::int16_t));

struct RustBuffer {
    SearchBuffer value{nullptr, 0};
    RustBuffer() = default;
    RustBuffer(const RustBuffer&) = delete;
    RustBuffer& operator=(const RustBuffer&) = delete;
    ~RustBuffer() {
        if (value.data != nullptr) {
            sx_search_free(value.data, value.len);
        }
    }
};

struct ScopedUtf16 {
    JNIEnv* env = nullptr;
    jstring str = nullptr;
    jchar stack[kStackUtf16Cap];
    const jchar* pinned = nullptr;
    const std::uint16_t* ptr = nullptr;
    std::size_t len = 0;

    ScopedUtf16() = default;
    ScopedUtf16(const ScopedUtf16&) = delete;
    ScopedUtf16& operator=(const ScopedUtf16&) = delete;

    ~ScopedUtf16() {
        release();
    }

    void release() {
        if (pinned != nullptr && env != nullptr && str != nullptr) {
            env->ReleaseStringChars(str, pinned);
        }
        pinned = nullptr;
    }

    bool load(JNIEnv* jniEnv, jstring jstr, jsize maxUnits) {
        release();
        env = jniEnv;
        str = jstr;
        ptr = nullptr;
        len = 0;
        if (jstr == nullptr || jniEnv->ExceptionCheck()) return false;
        const jsize length = jniEnv->GetStringLength(jstr);
        if (jniEnv->ExceptionCheck() || length < 0 || length > maxUnits) return false;
        len = static_cast<std::size_t>(length);
        if (len == 0) {
            ptr = reinterpret_cast<const std::uint16_t*>(stack);
            return true;
        }
        if (len <= kStackUtf16Cap) {
            jniEnv->GetStringRegion(jstr, 0, length, stack);
            if (jniEnv->ExceptionCheck()) return false;
            ptr = reinterpret_cast<const std::uint16_t*>(stack);
            return true;
        }
        pinned = jniEnv->GetStringChars(jstr, nullptr);
        if (pinned == nullptr || jniEnv->ExceptionCheck()) {
            release();
            return false;
        }
        ptr = reinterpret_cast<const std::uint16_t*>(pinned);
        return true;
    }
};

jstring utf16LeBufferToJString(JNIEnv* env, const SearchBuffer& buf) {
    if (buf.len == 0) {
        const jchar empty = 0;
        return env->NewString(&empty, 0);
    }
    if (buf.data == nullptr || buf.len > kMaxOutputBytes || (buf.len % 2) != 0) {
        return nullptr;
    }
    const std::size_t unitCount = buf.len / 2;
    return env->NewString(
        reinterpret_cast<const jchar*>(buf.data),
        static_cast<jsize>(unitCount));
}

void writeIntSlot(JNIEnv* env, jintArray arr, jint value) {
    if (arr != nullptr && !env->ExceptionCheck() && env->GetArrayLength(arr) >= 1) {
        env->SetIntArrayRegion(arr, 0, 1, &value);
    }
}
}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_suixing_agent_mcp_NativeMcpToolWireJni_nativeClassifyRpcLine(
    JNIEnv* env, jobject, jstring line, jintArray outAction, jlongArray outId
) {
    writeIntSlot(env, outAction, -1);
    if (line == nullptr || outAction == nullptr || outId == nullptr || env->ExceptionCheck()) {
        return nullptr;
    }
    if (env->GetArrayLength(outAction) < 1 || env->GetArrayLength(outId) < 1 ||
        env->ExceptionCheck()) {
        return nullptr;
    }
    try {
        ScopedUtf16 input;
        if (!input.load(env, line, kMaxRpcUnits)) return nullptr;

        std::int32_t action = 0;
        std::int64_t id = 0;
        RustBuffer reply;
        const int status = sx_mcp_classify_rpc_line(
            input.ptr, input.len, &action, &id, &reply.value);
        input.release();
        if (status != 0) return nullptr;

        jstring replyStr = nullptr;
        if (action == 2) {
            replyStr = utf16LeBufferToJString(env, reply.value);
            if (replyStr == nullptr || env->ExceptionCheck()) {
                return nullptr;
            }
        }
        const jlong jid = static_cast<jlong>(id);
        env->SetLongArrayRegion(outId, 0, 1, &jid);
        if (env->ExceptionCheck()) {
            if (replyStr != nullptr) env->DeleteLocalRef(replyStr);
            return nullptr;
        }
        const jint jaction = static_cast<jint>(action);
        env->SetIntArrayRegion(outAction, 0, 1, &jaction);
        if (env->ExceptionCheck()) {
            if (replyStr != nullptr) env->DeleteLocalRef(replyStr);
            return nullptr;
        }
        return replyStr;
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_mcp_NativeMcpToolWireJni_nativeMatchHttpResponse(
    JNIEnv* env, jobject, jstring payload, jlong expectedId
) {
    if (payload == nullptr || env->ExceptionCheck()) return -1;
    try {
        ScopedUtf16 input;
        if (!input.load(env, payload, kMaxRpcUnits)) return -1;

        std::int32_t action = 0;
        const int status = sx_mcp_match_http_response(
            input.ptr, input.len, static_cast<std::int64_t>(expectedId), &action);
        input.release();
        return status == 0 ? static_cast<jint>(action) : -1;
    } catch (...) {
        return -1;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_suixing_agent_mcp_NativeMcpToolWireJni_nativeRedactPreviewText(
    JNIEnv* env, jobject, jstring text, jboolean requireNonLenientJson, jintArray outStatus
) {
    writeIntSlot(env, outStatus, 4);
    if (text == nullptr || env->ExceptionCheck()) return nullptr;
    try {
        ScopedUtf16 input;
        if (!input.load(env, text, kMaxPreviewUnits)) return nullptr;

        RustBuffer output;
        const int status = sx_tool_preview_redact_text(
            input.ptr, input.len, requireNonLenientJson == JNI_TRUE, &output.value);
        input.release();

        if (status == 1) {
            writeIntSlot(env, outStatus, 1);
            return nullptr;
        }
        if (status != 0) {
            writeIntSlot(env, outStatus, static_cast<jint>(status));
            return nullptr;
        }
        if (output.value.len == 0) {
            writeIntSlot(env, outStatus, 1);
            return nullptr;
        }
        jstring result = utf16LeBufferToJString(env, output.value);
        if (result == nullptr || env->ExceptionCheck()) {
            writeIntSlot(env, outStatus, 4);
            return nullptr;
        }
        writeIntSlot(env, outStatus, 0);
        return result;
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_suixing_agent_mcp_NativeMcpToolWireJni_nativeProcessPcmChunk(
    JNIEnv* env, jobject, jshortArray samples, jint count, jbyteArray outLe, jdoubleArray outRms
) {
    if (samples == nullptr || outLe == nullptr || outRms == nullptr || env->ExceptionCheck()) {
        return -1.0f;
    }
    if (count <= 0 || count > kMaxPcmSamples) return -1.0f;
    const jsize sampleLen = env->GetArrayLength(samples);
    const jsize outLen = env->GetArrayLength(outLe);
    const jsize rmsLen = env->GetArrayLength(outRms);
    if (env->ExceptionCheck() || count > sampleLen || outLen < count * 2 || rmsLen < 1) {
        return -1.0f;
    }
    try {
        constexpr std::size_t kStackSamples = 4096;
        jshort stackIn[kStackSamples];
        std::uint8_t stackOut[kStackSamples * 2];
        std::vector<jshort> heapIn;
        std::vector<std::uint8_t> heapOut;

        const auto n = static_cast<std::size_t>(count);
        jshort* inPtr = stackIn;
        std::uint8_t* outPtr = stackOut;
        if (n > kStackSamples) {
            heapIn.resize(n);
            heapOut.resize(n * 2);
            inPtr = heapIn.data();
            outPtr = heapOut.data();
        }
        env->GetShortArrayRegion(samples, 0, count, inPtr);
        if (env->ExceptionCheck()) return -1.0f;

        double rms = 0.0;
        float level = 0.0f;
        const int status = sx_dictation_process_pcm_chunk(
            reinterpret_cast<const std::int16_t*>(inPtr), n, outPtr, &rms, &level);
        if (status != 0) return -1.0f;

        env->SetByteArrayRegion(outLe, 0, count * 2, reinterpret_cast<const jbyte*>(outPtr));
        if (env->ExceptionCheck()) return -1.0f;
        const jdouble jrms = static_cast<jdouble>(rms);
        env->SetDoubleArrayRegion(outRms, 0, 1, &jrms);
        if (env->ExceptionCheck()) return -1.0f;
        return static_cast<jfloat>(level);
    } catch (...) {
        return -1.0f;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_mcp_NativeMcpToolWireJni_nativeWavHeader(
    JNIEnv* env, jobject, jint sampleRate, jint channels, jint bitsPerSample, jint dataBytes
) {
    if (sampleRate <= 0 || channels <= 0 || channels > 0xFFFF ||
        bitsPerSample <= 0 || bitsPerSample > 0xFFFF || dataBytes < 0 || env->ExceptionCheck()) {
        return nullptr;
    }
    std::uint8_t header[44];
    const int status = sx_dictation_wav_header(
        static_cast<std::uint32_t>(sampleRate),
        static_cast<std::uint16_t>(channels),
        static_cast<std::uint16_t>(bitsPerSample),
        static_cast<std::uint32_t>(dataBytes),
        header);
    if (status != 0) return nullptr;
    jbyteArray out = env->NewByteArray(44);
    if (out == nullptr || env->ExceptionCheck()) return nullptr;
    env->SetByteArrayRegion(out, 0, 44, reinterpret_cast<const jbyte*>(header));
    if (env->ExceptionCheck()) {
        env->DeleteLocalRef(out);
        return nullptr;
    }
    return out;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_suixing_agent_mcp_NativeMcpToolWireJni_nativeExtractDictationText(
    JNIEnv* env, jobject, jstring jsonText, jintArray outStatus
) {
    writeIntSlot(env, outStatus, 4);
    if (jsonText == nullptr || env->ExceptionCheck()) return nullptr;
    try {
        ScopedUtf16 input;
        if (!input.load(env, jsonText, kMaxPreviewUnits)) return nullptr;

        RustBuffer output;
        const int status = sx_dictation_extract_text(input.ptr, input.len, &output.value);
        input.release();
        if (status == 1) {
            writeIntSlot(env, outStatus, 1);
            return nullptr;
        }
        if (status != 0) {
            writeIntSlot(env, outStatus, static_cast<jint>(status));
            return nullptr;
        }
        jstring result = utf16LeBufferToJString(env, output.value);
        if (result == nullptr || env->ExceptionCheck()) {
            writeIntSlot(env, outStatus, 4);
            return nullptr;
        }
        writeIntSlot(env, outStatus, 0);
        return result;
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_suixing_agent_mcp_NativeMcpToolWireJni_nativeBase64EncodeNoWrap(
    JNIEnv* env, jobject, jbyteArray bytes
) {
    if (bytes == nullptr || env->ExceptionCheck()) return nullptr;
    const jsize length = env->GetArrayLength(bytes);
    if (env->ExceptionCheck() || length < 0 || length > kMaxBase64InputBytes) return nullptr;
    try {
        constexpr std::size_t kStackBytes = 4096;
        std::uint8_t stackBuf[kStackBytes];
        std::vector<std::uint8_t> heapBuf;
        const auto len = static_cast<std::size_t>(length);
        std::uint8_t* ptr = stackBuf;
        if (len > kStackBytes) {
            heapBuf.resize(len);
            ptr = heapBuf.data();
        }
        if (len > 0) {
            env->GetByteArrayRegion(bytes, 0, length, reinterpret_cast<jbyte*>(ptr));
            if (env->ExceptionCheck()) return nullptr;
        }

        RustBuffer output;
        const int status = sx_base64_encode_no_wrap(ptr, len, &output.value);
        if (status != 0 || output.value.data == nullptr || output.value.len == 0 ||
            output.value.len > kMaxOutputBytes ||
            output.value.data[output.value.len - 1] != 0) {
            return nullptr;
        }
        return env->NewStringUTF(reinterpret_cast<const char*>(output.value.data));
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_suixing_agent_mcp_NativeMcpToolWireJni_nativeEncodeVirtualScreenStatus(
    JNIEnv* env, jobject,
    jboolean running, jint displayId, jint width, jint height,
    jboolean previewVisible, jboolean hasFrame, jboolean rootAvailable,
    jstring warning
) {
    if (env->ExceptionCheck()) return nullptr;
    try {
        ScopedUtf16 warnInput;
        const bool hasWarning = warning != nullptr;
        if (hasWarning && !warnInput.load(env, warning, kMaxWarningUnits)) {
            return nullptr;
        }
        RustBuffer output;
        const int status = sx_virtual_screen_status_json(
            running == JNI_TRUE,
            static_cast<std::int32_t>(displayId),
            static_cast<std::int32_t>(width),
            static_cast<std::int32_t>(height),
            previewVisible == JNI_TRUE,
            hasFrame == JNI_TRUE,
            rootAvailable == JNI_TRUE,
            hasWarning,
            hasWarning ? warnInput.ptr : nullptr,
            hasWarning ? warnInput.len : 0,
            &output.value);
        warnInput.release();
        if (status != 0) return nullptr;
        return utf16LeBufferToJString(env, output.value);
    } catch (...) {
        return nullptr;
    }
}
