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
int sx_usage_snapshot_read_file(
    const std::uint8_t* path, std::size_t path_len, std::int32_t expected_schema_version,
    SearchBuffer* output);
int sx_usage_snapshot_decode(
    const std::uint8_t* bytes, std::size_t bytes_len, std::int32_t expected_schema_version,
    SearchBuffer* output);
int sx_usage_snapshot_encode(
    const std::int32_t* ints, std::size_t ints_len,
    const std::int64_t* longs, std::size_t longs_len,
    std::size_t string_count, bool pretty,
    VisitString visit_string, void* visit_ctx,
    SearchBuffer* output);
int sx_deleted_usage_scan_dir(
    const std::uint8_t* dir_path, std::size_t dir_len, SearchBuffer* output);
int sx_deleted_usage_encode(
    const std::int32_t* ints, std::size_t ints_len,
    const std::int64_t* longs, std::size_t longs_len,
    std::size_t string_count,
    VisitString visit_string, void* visit_ctx,
    std::uint8_t* out_name, std::size_t out_name_cap,
    SearchBuffer* output);
}

namespace {
constexpr int kStatusOk = 0;
constexpr int kStatusRequestError = 2;
constexpr int kStatusFallback = 4;
constexpr jsize kMaxPathBytes = 4096;
constexpr jsize kMaxSnapshotInputBytes = 32 * 1024 * 1024;
constexpr std::size_t kMaxResponseBytes = 64 * 1024 * 1024;
constexpr jsize kDeletedFileNameLen = 69;

struct RustResponse {
    SearchBuffer value{nullptr, 0};
    RustResponse() = default;
    RustResponse(const RustResponse&) = delete;
    RustResponse& operator=(const RustResponse&) = delete;
    ~RustResponse() {
        if (value.data != nullptr) sx_search_free(value.data, value.len);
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

int visitUsageCacheString(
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
    const auto len = state.env->GetStringLength(str);
    if (state.env->ExceptionCheck()) {
        state.env->DeleteLocalRef(element);
        return kStatusRequestError;
    }
    int status = kStatusOk;
    if (len == 0) {
        status = consumer(consumerCtx, nullptr, 0, false);
    } else if (len <= 1024) {
        jchar stackUnits[1024];
        state.env->GetStringRegion(str, 0, len, stackUnits);
        if (state.env->ExceptionCheck()) {
            state.env->DeleteLocalRef(element);
            return kStatusRequestError;
        }
        status = consumer(
            consumerCtx,
            reinterpret_cast<const std::uint16_t*>(stackUnits),
            static_cast<std::size_t>(len),
            false);
    } else {
        const jchar* chars = state.env->GetStringChars(str, nullptr);
        if (!chars || state.env->ExceptionCheck()) {
            if (chars) state.env->ReleaseStringChars(str, chars);
            state.env->DeleteLocalRef(element);
            return kStatusRequestError;
        }
        status = consumer(
            consumerCtx,
            reinterpret_cast<const std::uint16_t*>(chars),
            static_cast<std::size_t>(len),
            false);
        state.env->ReleaseStringChars(str, chars);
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

    // Rust owns response.data until this synchronous sink call returns.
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
Java_com_suixing_agent_data_NativeUsageCacheJni_nativeReadSnapshotFile(
    JNIEnv* env, jobject, jbyteArray pathUtf8, jint expectedSchemaVersion, jobject sink
) {
    if (pathUtf8 == nullptr || sink == nullptr) return kStatusRequestError;
    const jsize pathLen = env->GetArrayLength(pathUtf8);
    if (env->ExceptionCheck() || pathLen <= 0 || pathLen > kMaxPathBytes) {
        return kStatusFallback;
    }
    std::uint8_t pathBuf[kMaxPathBytes];
    env->GetByteArrayRegion(pathUtf8, 0, pathLen, reinterpret_cast<jbyte*>(pathBuf));
    if (env->ExceptionCheck()) return kStatusFallback;

    RustResponse response;
    const int status = sx_usage_snapshot_read_file(
        pathBuf, static_cast<std::size_t>(pathLen), expectedSchemaVersion, &response.value);
    if (status != kStatusOk) return status;
    return deliverDirectBuffer(env, sink, response.value);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeUsageCacheJni_nativeDecodeSnapshot(
    JNIEnv* env, jobject, jbyteArray bytes, jint expectedSchemaVersion, jobject sink
) {
    if (bytes == nullptr || sink == nullptr) return kStatusRequestError;
    const jsize byteLen = env->GetArrayLength(bytes);
    if (env->ExceptionCheck() || byteLen < 0 || byteLen > kMaxSnapshotInputBytes) {
        return kStatusFallback;
    }
    try {
        std::vector<std::uint8_t> buf(static_cast<std::size_t>(byteLen));
        if (byteLen > 0) {
            env->GetByteArrayRegion(bytes, 0, byteLen, reinterpret_cast<jbyte*>(buf.data()));
            if (env->ExceptionCheck()) return kStatusFallback;
        }
        RustResponse response;
        const int status = sx_usage_snapshot_decode(
            buf.data(), buf.size(), expectedSchemaVersion, &response.value);
        if (status != kStatusOk) return status;
        return deliverDirectBuffer(env, sink, response.value);
    } catch (const std::bad_alloc&) {
        return kStatusFallback;
    } catch (const std::exception&) {
        return kStatusFallback;
    } catch (...) {
        return kStatusFallback;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeUsageCacheJni_nativeEncodeSnapshot(
    JNIEnv* env, jobject, jobjectArray strings, jintArray ints, jlongArray longs, jboolean pretty
) {
    if (!strings || !ints || !longs) return nullptr;
    const jsize strCount = env->GetArrayLength(strings);
    const jsize intLen = env->GetArrayLength(ints);
    const jsize longLen = env->GetArrayLength(longs);
    if (env->ExceptionCheck() || strCount < 1 || intLen < 2 || longLen < 0) return nullptr;
    try {
        SmallBuffer<jint, 256> intBuf;
        SmallBuffer<jlong, 256> longBuf;
        auto* intPtr = intBuf.prepare(static_cast<std::size_t>(intLen));
        env->GetIntArrayRegion(ints, 0, intLen, intPtr);
        if (env->ExceptionCheck()) return nullptr;
        auto* longPtr = longBuf.prepare(static_cast<std::size_t>(longLen));
        if (longLen > 0) {
            env->GetLongArrayRegion(longs, 0, longLen, longPtr);
            if (env->ExceptionCheck()) return nullptr;
        }
        StringArrayVisitor visitor{env, strings, strCount};
        RustResponse response;
        const int status = sx_usage_snapshot_encode(
            reinterpret_cast<const std::int32_t*>(intBuf.data()), intBuf.size(),
            reinterpret_cast<const std::int64_t*>(longBuf.data()), longBuf.size(),
            static_cast<std::size_t>(strCount),
            pretty == JNI_TRUE,
            visitUsageCacheString, &visitor, &response.value);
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

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeUsageCacheJni_nativeScanDeletedDir(
    JNIEnv* env, jobject, jbyteArray dirUtf8, jobject sink
) {
    if (dirUtf8 == nullptr || sink == nullptr) return kStatusRequestError;
    const jsize dirLen = env->GetArrayLength(dirUtf8);
    if (env->ExceptionCheck() || dirLen <= 0 || dirLen > kMaxPathBytes) {
        return kStatusFallback;
    }
    std::uint8_t pathBuf[kMaxPathBytes];
    env->GetByteArrayRegion(dirUtf8, 0, dirLen, reinterpret_cast<jbyte*>(pathBuf));
    if (env->ExceptionCheck()) return kStatusFallback;

    RustResponse response;
    const int status = sx_deleted_usage_scan_dir(
        pathBuf, static_cast<std::size_t>(dirLen), &response.value);
    if (status != kStatusOk) return status;
    return deliverDirectBuffer(env, sink, response.value);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeUsageCacheJni_nativeEncodeDeletedUsage(
    JNIEnv* env, jobject, jobjectArray strings, jintArray ints, jlongArray longs,
    jbyteArray outFileName
) {
    if (!strings || !ints || !longs || !outFileName) return nullptr;
    const jsize strCount = env->GetArrayLength(strings);
    const jsize intLen = env->GetArrayLength(ints);
    const jsize longLen = env->GetArrayLength(longs);
    const jsize nameLen = env->GetArrayLength(outFileName);
    if (env->ExceptionCheck() || strCount < 3 || intLen < 5 || longLen < 3 ||
        nameLen != kDeletedFileNameLen) {
        return nullptr;
    }
    try {
        SmallBuffer<jint, 128> intBuf;
        SmallBuffer<jlong, 128> longBuf;
        auto* intPtr = intBuf.prepare(static_cast<std::size_t>(intLen));
        env->GetIntArrayRegion(ints, 0, intLen, intPtr);
        if (env->ExceptionCheck()) return nullptr;
        auto* longPtr = longBuf.prepare(static_cast<std::size_t>(longLen));
        env->GetLongArrayRegion(longs, 0, longLen, longPtr);
        if (env->ExceptionCheck()) return nullptr;

        StringArrayVisitor visitor{env, strings, strCount};
        std::uint8_t fileName[kDeletedFileNameLen];
        RustResponse response;
        const int status = sx_deleted_usage_encode(
            reinterpret_cast<const std::int32_t*>(intBuf.data()), intBuf.size(),
            reinterpret_cast<const std::int64_t*>(longBuf.data()), longBuf.size(),
            static_cast<std::size_t>(strCount),
            visitUsageCacheString, &visitor,
            fileName, static_cast<std::size_t>(kDeletedFileNameLen),
            &response.value);
        if (status != kStatusOk) return nullptr;
        env->SetByteArrayRegion(
            outFileName, 0, kDeletedFileNameLen, reinterpret_cast<const jbyte*>(fileName));
        if (env->ExceptionCheck()) return nullptr;
        return copyResponseBytes(env, response.value);
    } catch (const std::bad_alloc&) {
        return nullptr;
    } catch (const std::exception&) {
        return nullptr;
    } catch (...) {
        return nullptr;
    }
}
