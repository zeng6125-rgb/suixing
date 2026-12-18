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

int sx_viewport_decode(
    const std::uint8_t* bytes, std::size_t bytes_len, SearchBuffer* output);
int sx_viewport_decode_batch_u16(
    std::size_t count, VisitString visit_string, void* visit_ctx, SearchBuffer* output);
int sx_viewport_encode(
    const std::int32_t* ints, std::size_t ints_len,
    std::size_t string_count,
    VisitString visit_string, void* visit_ctx,
    SearchBuffer* output);

int sx_todos_read_file(
    const std::uint8_t* path, std::size_t path_len, SearchBuffer* output);
int sx_todos_decode(
    const std::uint8_t* bytes, std::size_t bytes_len, SearchBuffer* output);
int sx_todos_encode(
    std::size_t count, std::size_t string_count, bool pretty,
    VisitString visit_string, void* visit_ctx,
    SearchBuffer* output);

int sx_goal_read_file(
    const std::uint8_t* path, std::size_t path_len, SearchBuffer* output);
int sx_goal_decode(
    const std::uint8_t* bytes, std::size_t bytes_len, SearchBuffer* output);
int sx_goal_encode(
    const std::int32_t* ints, std::size_t ints_len,
    const std::int64_t* longs, std::size_t longs_len,
    std::size_t string_count, bool pretty,
    VisitString visit_string, void* visit_ctx,
    SearchBuffer* output);

int sx_schedules_read_file(
    const std::uint8_t* path, std::size_t path_len, SearchBuffer* output);
int sx_schedules_decode(
    const std::uint8_t* bytes, std::size_t bytes_len, SearchBuffer* output);
int sx_schedules_encode(
    const std::int32_t* enabled_flags, std::size_t enabled_len,
    const std::int64_t* longs, std::size_t longs_len,
    std::size_t string_count, bool pretty,
    VisitString visit_string, void* visit_ctx,
    SearchBuffer* output);
}

namespace {
constexpr int kStatusOk = 0;
constexpr int kStatusRequestError = 2;
constexpr int kStatusFallback = 4;
constexpr jsize kMaxPathBytes = 4096;
constexpr jsize kMaxStoreInputBytes = 16 * 1024 * 1024;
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

int visitAppStoreString(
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

using ReadFileFn = int (*)(const std::uint8_t*, std::size_t, SearchBuffer*);
using DecodeBytesFn = int (*)(const std::uint8_t*, std::size_t, SearchBuffer*);

int runReadFile(JNIEnv* env, jbyteArray pathUtf8, jobject sink, ReadFileFn fn) {
    if (pathUtf8 == nullptr || sink == nullptr) return kStatusRequestError;
    const jsize pathLen = env->GetArrayLength(pathUtf8);
    if (env->ExceptionCheck() || pathLen <= 0 || pathLen > kMaxPathBytes) {
        return kStatusFallback;
    }
    std::uint8_t pathBuf[kMaxPathBytes];
    env->GetByteArrayRegion(pathUtf8, 0, pathLen, reinterpret_cast<jbyte*>(pathBuf));
    if (env->ExceptionCheck()) return kStatusFallback;

    RustResponse response;
    const int status = fn(pathBuf, static_cast<std::size_t>(pathLen), &response.value);
    if (status != kStatusOk) return status;
    return deliverDirectBuffer(env, sink, response.value);
}

int runDecodeBytes(JNIEnv* env, jbyteArray bytes, jobject sink, DecodeBytesFn fn) {
    if (bytes == nullptr || sink == nullptr) return kStatusRequestError;
    const jsize byteLen = env->GetArrayLength(bytes);
    if (env->ExceptionCheck() || byteLen < 0 || byteLen > kMaxStoreInputBytes) {
        return kStatusFallback;
    }
    try {
        SmallBuffer<std::uint8_t, 4096> buf;
        auto* ptr = buf.prepare(static_cast<std::size_t>(byteLen));
        if (byteLen > 0) {
            env->GetByteArrayRegion(bytes, 0, byteLen, reinterpret_cast<jbyte*>(ptr));
            if (env->ExceptionCheck()) return kStatusFallback;
        }
        RustResponse response;
        const int status = fn(buf.data(), buf.size(), &response.value);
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
}  // namespace

// ─── 1. ViewportBookmark ────────────────────────────────────────────────────

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeAppStoresJni_nativeDecodeViewport(
    JNIEnv* env, jobject, jbyteArray bytes, jobject sink
) {
    return runDecodeBytes(env, bytes, sink, sx_viewport_decode);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeAppStoresJni_nativeDecodeViewportBatch(
    JNIEnv* env, jobject, jobjectArray jsons, jobject sink
) {
    if (jsons == nullptr || sink == nullptr) return kStatusRequestError;
    const jsize count = env->GetArrayLength(jsons);
    if (env->ExceptionCheck() || count < 0) return kStatusFallback;

    StringArrayVisitor visitor{env, jsons, count};
    RustResponse response;
    const int status = sx_viewport_decode_batch_u16(
        static_cast<std::size_t>(count),
        visitAppStoreString,
        &visitor,
        &response.value);
    if (status != kStatusOk) return status;
    return deliverDirectBuffer(env, sink, response.value);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeAppStoresJni_nativeEncodeViewport(
    JNIEnv* env, jobject, jobjectArray strings, jintArray ints
) {
    if (!strings || !ints) return nullptr;
    const jsize strCount = env->GetArrayLength(strings);
    const jsize intLen = env->GetArrayLength(ints);
    if (env->ExceptionCheck() || strCount < 5 || intLen != 6) return nullptr;

    jint intBuf[6];
    env->GetIntArrayRegion(ints, 0, 6, intBuf);
    if (env->ExceptionCheck()) return nullptr;

    StringArrayVisitor visitor{env, strings, strCount};
    RustResponse response;
    const int status = sx_viewport_encode(
        reinterpret_cast<const std::int32_t*>(intBuf), 6,
        static_cast<std::size_t>(strCount),
        visitAppStoreString, &visitor, &response.value);
    if (status != kStatusOk) return nullptr;
    return copyResponseBytes(env, response.value);
}

// ─── 2. TodoStore ───────────────────────────────────────────────────────────

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeAppStoresJni_nativeReadTodosFile(
    JNIEnv* env, jobject, jbyteArray pathUtf8, jobject sink
) {
    return runReadFile(env, pathUtf8, sink, sx_todos_read_file);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeAppStoresJni_nativeDecodeTodos(
    JNIEnv* env, jobject, jbyteArray bytes, jobject sink
) {
    return runDecodeBytes(env, bytes, sink, sx_todos_decode);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeAppStoresJni_nativeEncodeTodos(
    JNIEnv* env, jobject, jobjectArray strings, jint count, jboolean pretty
) {
    if (!strings || count < 0) return nullptr;
    const jsize strCount = env->GetArrayLength(strings);
    if (env->ExceptionCheck() || strCount < 0) return nullptr;

    StringArrayVisitor visitor{env, strings, strCount};
    RustResponse response;
    const int status = sx_todos_encode(
        static_cast<std::size_t>(count),
        static_cast<std::size_t>(strCount),
        pretty == JNI_TRUE,
        visitAppStoreString, &visitor, &response.value);
    if (status != kStatusOk) return nullptr;
    return copyResponseBytes(env, response.value);
}

// ─── 3. GoalStore ───────────────────────────────────────────────────────────

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeAppStoresJni_nativeReadGoalFile(
    JNIEnv* env, jobject, jbyteArray pathUtf8, jobject sink
) {
    return runReadFile(env, pathUtf8, sink, sx_goal_read_file);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeAppStoresJni_nativeDecodeGoal(
    JNIEnv* env, jobject, jbyteArray bytes, jobject sink
) {
    return runDecodeBytes(env, bytes, sink, sx_goal_decode);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeAppStoresJni_nativeEncodeGoal(
    JNIEnv* env, jobject, jobjectArray strings, jintArray ints, jlongArray longs, jboolean pretty
) {
    if (!strings || !ints || !longs) return nullptr;
    const jsize strCount = env->GetArrayLength(strings);
    const jsize intLen = env->GetArrayLength(ints);
    const jsize longLen = env->GetArrayLength(longs);
    if (env->ExceptionCheck() || strCount != 5 || intLen != 2 || longLen != 2) return nullptr;

    jint intBuf[2];
    jlong longBuf[2];
    env->GetIntArrayRegion(ints, 0, 2, intBuf);
    if (env->ExceptionCheck()) return nullptr;
    env->GetLongArrayRegion(longs, 0, 2, longBuf);
    if (env->ExceptionCheck()) return nullptr;

    StringArrayVisitor visitor{env, strings, strCount};
    RustResponse response;
    const int status = sx_goal_encode(
        reinterpret_cast<const std::int32_t*>(intBuf), 2,
        reinterpret_cast<const std::int64_t*>(longBuf), 2,
        static_cast<std::size_t>(strCount),
        pretty == JNI_TRUE,
        visitAppStoreString, &visitor, &response.value);
    if (status != kStatusOk) return nullptr;
    return copyResponseBytes(env, response.value);
}

// ─── 4. ScheduleStore ───────────────────────────────────────────────────────

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeAppStoresJni_nativeReadSchedulesFile(
    JNIEnv* env, jobject, jbyteArray pathUtf8, jobject sink
) {
    return runReadFile(env, pathUtf8, sink, sx_schedules_read_file);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeAppStoresJni_nativeDecodeSchedules(
    JNIEnv* env, jobject, jbyteArray bytes, jobject sink
) {
    return runDecodeBytes(env, bytes, sink, sx_schedules_decode);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeAppStoresJni_nativeEncodeSchedules(
    JNIEnv* env, jobject, jobjectArray strings, jintArray enabledFlags, jlongArray longs,
    jboolean pretty
) {
    if (!strings || !enabledFlags || !longs) return nullptr;
    const jsize strCount = env->GetArrayLength(strings);
    const jsize enabledLen = env->GetArrayLength(enabledFlags);
    const jsize longLen = env->GetArrayLength(longs);
    if (env->ExceptionCheck() || strCount < 0 || enabledLen < 0 || longLen < 0) return nullptr;

    try {
        SmallBuffer<jint, 64> enabledBuf;
        SmallBuffer<jlong, 256> longBuf;
        auto* enabledPtr = enabledBuf.prepare(static_cast<std::size_t>(enabledLen));
        if (enabledLen > 0) {
            env->GetIntArrayRegion(enabledFlags, 0, enabledLen, enabledPtr);
            if (env->ExceptionCheck()) return nullptr;
        }
        auto* longPtr = longBuf.prepare(static_cast<std::size_t>(longLen));
        if (longLen > 0) {
            env->GetLongArrayRegion(longs, 0, longLen, longPtr);
            if (env->ExceptionCheck()) return nullptr;
        }

        StringArrayVisitor visitor{env, strings, strCount};
        RustResponse response;
        const int status = sx_schedules_encode(
            reinterpret_cast<const std::int32_t*>(enabledBuf.data()), enabledBuf.size(),
            reinterpret_cast<const std::int64_t*>(longBuf.data()), longBuf.size(),
            static_cast<std::size_t>(strCount),
            pretty == JNI_TRUE,
            visitAppStoreString, &visitor, &response.value);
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
