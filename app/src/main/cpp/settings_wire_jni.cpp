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
using StringConsumer = int (*)(void*, const std::uint16_t*, std::size_t, bool);
using VisitString = int (*)(void*, std::size_t, StringConsumer, void*);

void sx_search_free(std::uint8_t* data, std::size_t len);

int sx_settings_has_plain_secret(const std::uint16_t* units, std::size_t len);
int sx_settings_decode(
    const std::uint16_t* units, std::size_t len, SearchBuffer* output);
int sx_settings_encode(
    const std::int32_t* ints, std::size_t ints_len,
    const std::int64_t* longs, std::size_t longs_len,
    std::size_t string_count,
    VisitString visit_string, void* visit_ctx,
    SearchBuffer* output);
}

namespace {
constexpr int kStatusOk = 0;
constexpr int kStatusRequestError = 2;
constexpr int kStatusFallback = 4;
constexpr jsize kMaxInputUnits = 8 * 1024 * 1024;
constexpr std::size_t kMaxResponseBytes = 32 * 1024 * 1024;

struct RustResponse {
    SearchBuffer value{nullptr, 0};
    RustResponse() = default;
    RustResponse(const RustResponse&) = delete;
    RustResponse& operator=(const RustResponse&) = delete;
    ~RustResponse() {
        if (value.data != nullptr) sx_search_free(value.data, value.len);
    }
};

struct ScopedStringChars {
    JNIEnv* env;
    jstring str;
    const jchar* chars;

    ScopedStringChars(JNIEnv* e, jstring s) noexcept
        : env(e), str(s), chars(e->GetStringChars(s, nullptr)) {}
    ScopedStringChars(const ScopedStringChars&) = delete;
    ScopedStringChars& operator=(const ScopedStringChars&) = delete;
    ~ScopedStringChars() {
        if (chars != nullptr) env->ReleaseStringChars(str, chars);
    }
};

template <typename T, std::size_t StackCapacity>
struct SmallBuffer {
    T stack[StackCapacity];
    std::vector<T> heap;
    T* dataPtr = stack;
    std::size_t count = 0;

    T* prepare(std::size_t size) {
        count = size;
        if (size <= StackCapacity) {
            dataPtr = stack;
        } else {
            heap.resize(size);
            dataPtr = heap.data();
        }
        return dataPtr;
    }
    const T* data() const noexcept { return dataPtr; }
    std::size_t size() const noexcept { return count; }
};

struct StringArrayVisitor {
    JNIEnv* env;
    jobjectArray strings;
    jsize count;
};

int visitSettingsString(
    void* context, std::size_t index, StringConsumer consumer, void* consumerCtx
) noexcept {
    auto& state = *static_cast<StringArrayVisitor*>(context);
    if (index >= static_cast<std::size_t>(state.count)) return kStatusRequestError;
    jobject element = state.env->GetObjectArrayElement(state.strings, static_cast<jsize>(index));
    if (state.env->ExceptionCheck()) return kStatusRequestError;
    if (element == nullptr) {
        return consumer(consumerCtx, nullptr, 0, true);
    }
    auto str = static_cast<jstring>(element);
    const jsize len = state.env->GetStringLength(str);
    if (state.env->ExceptionCheck() || len < 0) {
        state.env->DeleteLocalRef(element);
        return kStatusRequestError;
    }
    int status = kStatusOk;
    if (len == 0) {
        status = consumer(consumerCtx, nullptr, 0, false);
    } else {
        ScopedStringChars guard(state.env, str);
        if (guard.chars == nullptr || state.env->ExceptionCheck()) {
            state.env->DeleteLocalRef(element);
            return kStatusRequestError;
        }
        status = consumer(
            consumerCtx,
            reinterpret_cast<const std::uint16_t*>(guard.chars),
            static_cast<std::size_t>(len),
            false);
    }
    state.env->DeleteLocalRef(element);
    return status;
}

int deliverDirectBuffer(JNIEnv* env, jobject sink, const SearchBuffer& response) {
    if (sink == nullptr) return kStatusRequestError;
    if (response.data == nullptr || response.len == 0 || response.len > kMaxResponseBytes) {
        return kStatusFallback;
    }
    jclass cls = env->GetObjectClass(sink);
    if (cls == nullptr || env->ExceptionCheck()) return kStatusFallback;
    const jmethodID accept = env->GetMethodID(cls, "accept", "(Ljava/nio/ByteBuffer;)V");
    env->DeleteLocalRef(cls);
    if (accept == nullptr || env->ExceptionCheck()) return kStatusFallback;

    // Rust owns response.data until this synchronous sink callback returns.
    jobject buffer = env->NewDirectByteBuffer(
        response.data, static_cast<jlong>(response.len));
    if (buffer == nullptr || env->ExceptionCheck()) return kStatusFallback;
    env->CallVoidMethod(sink, accept, buffer);
    env->DeleteLocalRef(buffer);
    if (env->ExceptionCheck()) return kStatusFallback;
    return kStatusOk;
}

jbyteArray copyResponseBytes(JNIEnv* env, const SearchBuffer& response) {
    if (response.len > kMaxResponseBytes ||
        (response.len > 0 && response.data == nullptr)) {
        return nullptr;
    }
    const auto size = static_cast<jsize>(response.len);
    jbyteArray result = env->NewByteArray(size);
    if (result == nullptr || env->ExceptionCheck()) return nullptr;
    if (size > 0) {
        env->SetByteArrayRegion(
            result, 0, size, reinterpret_cast<const jbyte*>(response.data));
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(result);
            return nullptr;
        }
    }
    return result;
}
}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeSettingsWireJni_nativeHasPlainSecret(
    JNIEnv* env, jobject, jstring rawJson
) {
    if (rawJson == nullptr) return kStatusFallback;
    const jsize len = env->GetStringLength(rawJson);
    if (env->ExceptionCheck() || len <= 0 || len > kMaxInputUnits) {
        return kStatusFallback;
    }
    ScopedStringChars guard(env, rawJson);
    if (guard.chars == nullptr || env->ExceptionCheck()) return kStatusFallback;
    return sx_settings_has_plain_secret(
        reinterpret_cast<const std::uint16_t*>(guard.chars),
        static_cast<std::size_t>(len));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeSettingsWireJni_nativeDecodeSettings(
    JNIEnv* env, jobject, jstring rawJson, jobject sink
) {
    if (rawJson == nullptr || sink == nullptr) return kStatusRequestError;
    const jsize len = env->GetStringLength(rawJson);
    if (env->ExceptionCheck() || len <= 0 || len > kMaxInputUnits) {
        return kStatusFallback;
    }
    ScopedStringChars guard(env, rawJson);
    if (guard.chars == nullptr || env->ExceptionCheck()) return kStatusFallback;

    RustResponse response;
    const int status = sx_settings_decode(
        reinterpret_cast<const std::uint16_t*>(guard.chars),
        static_cast<std::size_t>(len),
        &response.value);
    if (status != kStatusOk) return status;
    return deliverDirectBuffer(env, sink, response.value);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeSettingsWireJni_nativeEncodeSettings(
    JNIEnv* env, jobject, jintArray ints, jlongArray longs, jobjectArray strings
) {
    if (ints == nullptr || longs == nullptr || strings == nullptr) return nullptr;
    const jsize intLen = env->GetArrayLength(ints);
    const jsize longLen = env->GetArrayLength(longs);
    const jsize strCount = env->GetArrayLength(strings);
    if (env->ExceptionCheck() || intLen < 0 || longLen < 0 || strCount < 0) return nullptr;
    try {
        SmallBuffer<jint, 256> intBuf;
        SmallBuffer<jlong, 32> longBuf;
        auto* intPtr = intBuf.prepare(static_cast<std::size_t>(intLen));
        if (intLen > 0) {
            env->GetIntArrayRegion(ints, 0, intLen, intPtr);
            if (env->ExceptionCheck()) return nullptr;
        }
        auto* longPtr = longBuf.prepare(static_cast<std::size_t>(longLen));
        if (longLen > 0) {
            env->GetLongArrayRegion(longs, 0, longLen, longPtr);
            if (env->ExceptionCheck()) return nullptr;
        }
        StringArrayVisitor visitor{env, strings, strCount};
        RustResponse response;
        const int status = sx_settings_encode(
            reinterpret_cast<const std::int32_t*>(intBuf.data()), intBuf.size(),
            reinterpret_cast<const std::int64_t*>(longBuf.data()), longBuf.size(),
            static_cast<std::size_t>(strCount),
            visitSettingsString, &visitor, &response.value);
        if (status != kStatusOk) return nullptr;
        return copyResponseBytes(env, response.value);
    } catch (const std::bad_alloc&) {
        return nullptr;
    } catch (const std::exception&) {
        return nullptr;
    } catch (...) {
        return nullptr;
    }
}
