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
struct Utf16Buffer {
    std::uint16_t* data;
    std::size_t len;
};
int sx_web_html_to_text_u16(const std::uint16_t* input, std::size_t len, Utf16Buffer* output);
int sx_web_decode_entities_u16(const std::uint16_t* input, std::size_t len, Utf16Buffer* output);
int sx_web_parse_ddg(const std::uint16_t* input, std::size_t len, std::int32_t count,
                     SearchBuffer* output);
int sx_web_fetch_bytes_u16(const std::uint8_t* bytes, std::size_t bytes_len,
                           const std::uint16_t* content_type, std::size_t ct_len,
                           const std::uint16_t* truncated_notice, std::size_t notice_len,
                           std::int32_t raw, std::int32_t max_chars, Utf16Buffer* output);
int sx_web_parse_ddg_bytes(const std::uint8_t* bytes, std::size_t bytes_len,
                           const std::uint16_t* content_type, std::size_t ct_len,
                           const std::uint16_t* truncated_notice, std::size_t notice_len,
                           std::int32_t count, SearchBuffer* output);
int sx_web_format_tavily_bytes_u16(const std::uint8_t* bytes, std::size_t bytes_len,
                                   std::int32_t count, Utf16Buffer* output);
void sx_search_free(std::uint8_t* data, std::size_t len);
void sx_utf16_free(std::uint16_t* data, std::size_t len);
}

namespace {
constexpr jsize kMaxInputUnits = 4 * 1024 * 1024;
constexpr std::size_t kMaxOutputBytes = 16 * 1024 * 1024;
constexpr std::size_t kMaxOutputUnits = kMaxOutputBytes / 2;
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
struct HybridByteInput {
    JNIEnv* env;
    jbyteArray source;
    std::uint8_t stack[StackCapacity];
    jbyte* pinned = nullptr;
    const std::uint8_t* dataPtr = nullptr;
    std::size_t count = 0;

    HybridByteInput(JNIEnv* e, jbyteArray arr, jsize length)
        : env(e), source(arr), count(length > 0 ? static_cast<std::size_t>(length) : 0) {
        if (length <= 0) return;
        if (count <= StackCapacity) {
            e->GetByteArrayRegion(arr, 0, length, reinterpret_cast<jbyte*>(stack));
            if (!e->ExceptionCheck()) dataPtr = stack;
        } else {
            pinned = e->GetByteArrayElements(arr, nullptr);
            if (pinned != nullptr && !e->ExceptionCheck()) {
                dataPtr = reinterpret_cast<const std::uint8_t*>(pinned);
            }
        }
    }
    ~HybridByteInput() {
        if (pinned != nullptr) env->ReleaseByteArrayElements(source, pinned, JNI_ABORT);
    }
    HybridByteInput(const HybridByteInput&) = delete;
    HybridByteInput& operator=(const HybridByteInput&) = delete;
};

jstring runUtf16(
        JNIEnv* env, jstring input,
        int (*fn)(const std::uint16_t*, std::size_t, Utf16Buffer*),
        const char* errorMessage) {
    if (input == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null HTML input.");
        return nullptr;
    }
    const jsize length = env->GetStringLength(input);
    if (env->ExceptionCheck() || length < 0 || length > kMaxInputUnits) return nullptr;
    try {
        HybridUtf16Input<2048> units(env, input, length);
        if (env->ExceptionCheck() || (units.count > 0 && units.dataPtr == nullptr)) return nullptr;
        RustUtf16Response response;
        const int status = fn(reinterpret_cast<const std::uint16_t*>(units.dataPtr), units.count, &response.value);
        if (status == 4) return nullptr;
        if (status != 0) {
            throwJava(env, "java/io/IOException", status == 3 ? "Native web HTML core panicked." : errorMessage);
            return nullptr;
        }
        if (response.value.len > kMaxOutputUnits ||
            (response.value.len > 0 && response.value.data == nullptr)) {
            throwJava(env, "java/io/IOException", errorMessage);
            return nullptr;
        }
        if (response.value.len == 0) {
            static const jchar kEmpty = 0;
            return env->NewString(&kEmpty, 0);
        }
        return env->NewString(
            reinterpret_cast<const jchar*>(response.value.data),
            static_cast<jsize>(response.value.len));
    } catch (const std::bad_alloc&) {
        throwJava(env, "java/lang/OutOfMemoryError", "Unable to allocate native web HTML buffer.");
    } catch (const std::exception&) {
        throwJava(env, "java/io/IOException", errorMessage);
    } catch (...) {
        throwJava(env, "java/io/IOException", errorMessage);
    }
    return nullptr;
}
}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_suixing_agent_tools_NativeWebHtmlJni_nativeHtmlToText(JNIEnv* env, jobject, jstring html) {
    return runUtf16(env, html, sx_web_html_to_text_u16, "Native HTML-to-text conversion failed.");
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_suixing_agent_tools_NativeWebHtmlJni_nativeDecodeEntities(JNIEnv* env, jobject, jstring text) {
    return runUtf16(env, text, sx_web_decode_entities_u16, "Native HTML entity decoding failed.");
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_tools_NativeWebHtmlJni_nativeParseDuckDuckGo(
        JNIEnv* env, jobject, jstring html, jint count) {
    if (html == nullptr || count < 0 || env->ExceptionCheck()) return nullptr;
    const jsize length = env->GetStringLength(html);
    if (env->ExceptionCheck() || length < 0 || length > kMaxInputUnits) return nullptr;
    try {
        HybridUtf16Input<4096> units(env, html, length);
        if (env->ExceptionCheck() || (units.count > 0 && units.dataPtr == nullptr)) return nullptr;
        RustResponse response;
        const int status = sx_web_parse_ddg(
                reinterpret_cast<const std::uint16_t*>(units.dataPtr),
                units.count,
                count,
                &response.value);
        if (status != 0) return nullptr;
        if (response.value.len > kMaxOutputBytes ||
            (response.value.len > 0 && response.value.data == nullptr)) {
            return nullptr;
        }
        const auto resultSize = static_cast<jsize>(response.value.len);
        jbyteArray result = env->NewByteArray(resultSize);
        if (result == nullptr || env->ExceptionCheck()) return nullptr;
        if (resultSize > 0) {
            env->SetByteArrayRegion(result, 0, resultSize,
                                    reinterpret_cast<const jbyte*>(response.value.data));
        }
        return env->ExceptionCheck() ? nullptr : result;
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_suixing_agent_tools_NativeWebHtmlJni_nativeFetchBytesToText(
        JNIEnv* env, jobject, jbyteArray bytes, jint bytesLen, jstring contentType,
        jstring truncatedNotice, jboolean raw, jint maxChars) {
    if (bytes == nullptr || bytesLen < 0 || maxChars <= 0 || env->ExceptionCheck()) return nullptr;
    const jsize arrLen = env->GetArrayLength(bytes);
    if (env->ExceptionCheck() || bytesLen > arrLen || bytesLen > kMaxInputUnits) return nullptr;
    if (bytesLen == 0) {
        static const jchar kEmpty = 0;
        return env->NewString(&kEmpty, 0);
    }
    const jsize ctLen = contentType != nullptr ? env->GetStringLength(contentType) : 0;
    const jsize noticeLen = truncatedNotice != nullptr ? env->GetStringLength(truncatedNotice) : 0;
    if (env->ExceptionCheck() || ctLen < 0 || ctLen > 8192 || noticeLen < 0 || noticeLen > 4096) {
        return nullptr;
    }
    try {
        HybridUtf16Input<256> ctUnits(env, contentType, ctLen);
        HybridUtf16Input<128> noticeUnits(env, truncatedNotice, noticeLen);
        if (env->ExceptionCheck()) return nullptr;
        HybridByteInput<4096> rawBytes(env, bytes, bytesLen);
        if (rawBytes.dataPtr == nullptr || env->ExceptionCheck()) return nullptr;
        RustUtf16Response response;
        const int status = sx_web_fetch_bytes_u16(
                rawBytes.dataPtr,
                rawBytes.count,
                reinterpret_cast<const std::uint16_t*>(ctUnits.dataPtr),
                ctUnits.count,
                reinterpret_cast<const std::uint16_t*>(noticeUnits.dataPtr),
                noticeUnits.count,
                raw == JNI_TRUE ? 1 : 0,
                maxChars,
                &response.value);
        if (status != 0 || response.value.len > kMaxOutputUnits ||
            (response.value.len > 0 && response.value.data == nullptr)) {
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

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_tools_NativeWebHtmlJni_nativeParseDuckDuckGoBytes(
        JNIEnv* env, jobject, jbyteArray bytes, jint bytesLen, jstring contentType,
        jstring truncatedNotice, jint count) {
    if (bytes == nullptr || bytesLen < 0 || count < 0 || env->ExceptionCheck()) return nullptr;
    const jsize arrLen = env->GetArrayLength(bytes);
    if (env->ExceptionCheck() || bytesLen > arrLen || bytesLen > kMaxInputUnits) return nullptr;
    const jsize ctLen = contentType != nullptr ? env->GetStringLength(contentType) : 0;
    const jsize noticeLen = truncatedNotice != nullptr ? env->GetStringLength(truncatedNotice) : 0;
    if (env->ExceptionCheck() || ctLen < 0 || ctLen > 8192 || noticeLen < 0 || noticeLen > 4096) {
        return nullptr;
    }
    try {
        HybridUtf16Input<256> ctUnits(env, contentType, ctLen);
        HybridUtf16Input<128> noticeUnits(env, truncatedNotice, noticeLen);
        if (env->ExceptionCheck()) return nullptr;
        HybridByteInput<4096> raw(env, bytes, bytesLen);
        if (bytesLen > 0 && (raw.dataPtr == nullptr || env->ExceptionCheck())) return nullptr;
        RustResponse response;
        const int status = sx_web_parse_ddg_bytes(
                raw.dataPtr,
                raw.count,
                reinterpret_cast<const std::uint16_t*>(ctUnits.dataPtr),
                ctUnits.count,
                reinterpret_cast<const std::uint16_t*>(noticeUnits.dataPtr),
                noticeUnits.count,
                count,
                &response.value);
        if (status != 0 || response.value.len > kMaxOutputBytes ||
            (response.value.len > 0 && response.value.data == nullptr)) {
            return nullptr;
        }
        const auto resultSize = static_cast<jsize>(response.value.len);
        jbyteArray result = env->NewByteArray(resultSize);
        if (result == nullptr || env->ExceptionCheck()) return nullptr;
        if (resultSize > 0) {
            env->SetByteArrayRegion(result, 0, resultSize,
                                    reinterpret_cast<const jbyte*>(response.value.data));
        }
        return env->ExceptionCheck() ? nullptr : result;
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_suixing_agent_tools_NativeWebHtmlJni_nativeFormatTavilyBytes(
        JNIEnv* env, jobject, jbyteArray bytes, jint bytesLen, jint count) {
    if (bytes == nullptr || bytesLen < 0 || count < 0 || env->ExceptionCheck()) return nullptr;
    const jsize arrLen = env->GetArrayLength(bytes);
    if (env->ExceptionCheck() || bytesLen > arrLen || bytesLen > kMaxInputUnits) return nullptr;
    try {
        HybridByteInput<4096> raw(env, bytes, bytesLen);
        if (bytesLen > 0 && (raw.dataPtr == nullptr || env->ExceptionCheck())) return nullptr;
        RustUtf16Response response;
        const int status = sx_web_format_tavily_bytes_u16(
                raw.dataPtr,
                raw.count,
                count,
                &response.value);
        if (status != 0 || response.value.len > kMaxOutputUnits ||
            (response.value.len > 0 && response.value.data == nullptr)) {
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
