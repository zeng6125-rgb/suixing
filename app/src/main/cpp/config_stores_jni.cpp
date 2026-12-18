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

// 1. McpStore
int sx_mcp_read_file(
    const std::uint8_t* path, std::size_t path_len, SearchBuffer* output);
int sx_mcp_decode(
    const std::uint8_t* bytes, std::size_t bytes_len, SearchBuffer* output);
int sx_mcp_encode(
    const std::int32_t* enabled_flags, std::size_t enabled_len,
    std::size_t string_count, bool pretty,
    VisitString visit_string, void* visit_ctx,
    SearchBuffer* output);

// 2. PluginStore
int sx_plugin_state_read_file(
    const std::uint8_t* path, std::size_t path_len, SearchBuffer* output);
int sx_plugin_state_decode(
    const std::uint8_t* bytes, std::size_t bytes_len, SearchBuffer* output);
int sx_plugin_state_encode(
    bool enabled, std::int64_t installed_at, bool pretty, SearchBuffer* output);

int sx_known_plugins_read_file(
    const std::uint8_t* path, std::size_t path_len, SearchBuffer* output);
int sx_known_plugins_decode(
    const std::uint8_t* bytes, std::size_t bytes_len, SearchBuffer* output);
int sx_known_plugins_encode(
    std::size_t id_count, std::int64_t updated_at, bool pretty,
    VisitString visit_string, void* visit_ctx,
    SearchBuffer* output);

int sx_string_map_read_file(
    const std::uint8_t* path, std::size_t path_len, SearchBuffer* output);
int sx_string_map_decode(
    const std::uint8_t* bytes, std::size_t bytes_len, SearchBuffer* output);
int sx_string_map_encode(
    std::size_t pair_count, std::size_t string_count, bool pretty,
    VisitString visit_string, void* visit_ctx,
    SearchBuffer* output);

// 3. SkillStore
int sx_string_set_read_file(
    const std::uint8_t* path, std::size_t path_len, SearchBuffer* output);
int sx_string_set_decode(
    const std::uint8_t* bytes, std::size_t bytes_len, SearchBuffer* output);
int sx_string_set_encode(
    std::size_t count, bool pretty,
    VisitString visit_string, void* visit_ctx,
    SearchBuffer* output);

int sx_skill_origins_read_file(
    const std::uint8_t* path, std::size_t path_len, SearchBuffer* output);
int sx_skill_origins_decode(
    const std::uint8_t* bytes, std::size_t bytes_len, SearchBuffer* output);
int sx_skill_origins_encode(
    const std::int64_t* ats, std::size_t ats_len,
    std::size_t string_count, bool pretty,
    VisitString visit_string, void* visit_ctx,
    SearchBuffer* output);

// 4. UserProfile
int sx_profile_state_read_file(
    const std::uint8_t* path, std::size_t path_len, SearchBuffer* output);
int sx_profile_state_decode(
    const std::uint8_t* bytes, std::size_t bytes_len, SearchBuffer* output);
int sx_profile_state_encode(
    std::int64_t last_profile_at, std::int32_t profile_turn_mark, SearchBuffer* output);

// 5. DrawerOrderStore
int sx_drawer_order_read_file(
    const std::uint8_t* path, std::size_t path_len, SearchBuffer* output);
int sx_drawer_order_decode(
    const std::uint8_t* bytes, std::size_t bytes_len, SearchBuffer* output);
int sx_drawer_order_encode(
    std::size_t pinned_count, std::size_t normal_count, std::size_t string_count,
    VisitString visit_string, void* visit_ctx,
    SearchBuffer* output);

// 6. PerfMonitor
int sx_perf_records_read_file(
    const std::uint8_t* path, std::size_t path_len, SearchBuffer* output);
int sx_perf_records_decode(
    const std::uint8_t* bytes, std::size_t bytes_len, SearchBuffer* output);
int sx_perf_records_encode(
    const std::int64_t* longs, std::size_t longs_len,
    const std::int32_t* ints, std::size_t ints_len,
    std::size_t string_count,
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

int visitConfigStoreString(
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
        ScopedStringChars guard(state.env, str);
        if (!guard.chars || state.env->ExceptionCheck()) {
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

// ─── 1. McpStore ────────────────────────────────────────────────────────────

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeReadMcpFile(
    JNIEnv* env, jobject, jbyteArray pathUtf8, jobject sink
) {
    return runReadFile(env, pathUtf8, sink, sx_mcp_read_file);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeDecodeMcp(
    JNIEnv* env, jobject, jbyteArray bytes, jobject sink
) {
    return runDecodeBytes(env, bytes, sink, sx_mcp_decode);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeEncodeMcp(
    JNIEnv* env, jobject, jobjectArray strings, jintArray enabledFlags, jboolean pretty
) {
    if (!strings || !enabledFlags) return nullptr;
    const jsize strCount = env->GetArrayLength(strings);
    const jsize enabledLen = env->GetArrayLength(enabledFlags);
    if (env->ExceptionCheck() || strCount < 0 || enabledLen < 0) return nullptr;
    try {
        SmallBuffer<jint, 64> enabledBuf;
        auto* enabledPtr = enabledBuf.prepare(static_cast<std::size_t>(enabledLen));
        if (enabledLen > 0) {
            env->GetIntArrayRegion(enabledFlags, 0, enabledLen, enabledPtr);
            if (env->ExceptionCheck()) return nullptr;
        }
        StringArrayVisitor visitor{env, strings, strCount};
        RustResponse response;
        const int status = sx_mcp_encode(
            reinterpret_cast<const std::int32_t*>(enabledBuf.data()), enabledBuf.size(),
            static_cast<std::size_t>(strCount), pretty == JNI_TRUE,
            visitConfigStoreString, &visitor, &response.value);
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

// ─── 2. PluginStore ─────────────────────────────────────────────────────────

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeReadPluginStateFile(
    JNIEnv* env, jobject, jbyteArray pathUtf8, jobject sink
) {
    return runReadFile(env, pathUtf8, sink, sx_plugin_state_read_file);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeDecodePluginState(
    JNIEnv* env, jobject, jbyteArray bytes, jobject sink
) {
    return runDecodeBytes(env, bytes, sink, sx_plugin_state_decode);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeEncodePluginState(
    JNIEnv* env, jobject, jboolean enabled, jlong installedAt, jboolean pretty
) {
    RustResponse response;
    const int status = sx_plugin_state_encode(
        enabled == JNI_TRUE,
        static_cast<std::int64_t>(installedAt),
        pretty == JNI_TRUE,
        &response.value);
    if (status != kStatusOk) return nullptr;
    return copyResponseBytes(env, response.value);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeReadKnownPluginsFile(
    JNIEnv* env, jobject, jbyteArray pathUtf8, jobject sink
) {
    return runReadFile(env, pathUtf8, sink, sx_known_plugins_read_file);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeDecodeKnownPlugins(
    JNIEnv* env, jobject, jbyteArray bytes, jobject sink
) {
    return runDecodeBytes(env, bytes, sink, sx_known_plugins_decode);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeEncodeKnownPlugins(
    JNIEnv* env, jobject, jobjectArray ids, jlong updatedAt, jboolean pretty
) {
    if (!ids) return nullptr;
    const jsize idCount = env->GetArrayLength(ids);
    if (env->ExceptionCheck() || idCount < 0) return nullptr;
    StringArrayVisitor visitor{env, ids, idCount};
    RustResponse response;
    const int status = sx_known_plugins_encode(
        static_cast<std::size_t>(idCount),
        static_cast<std::int64_t>(updatedAt),
        pretty == JNI_TRUE,
        visitConfigStoreString, &visitor, &response.value);
    if (status != kStatusOk) return nullptr;
    return copyResponseBytes(env, response.value);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeReadStringMapFile(
    JNIEnv* env, jobject, jbyteArray pathUtf8, jobject sink
) {
    return runReadFile(env, pathUtf8, sink, sx_string_map_read_file);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeDecodeStringMap(
    JNIEnv* env, jobject, jbyteArray bytes, jobject sink
) {
    return runDecodeBytes(env, bytes, sink, sx_string_map_decode);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeEncodeStringMap(
    JNIEnv* env, jobject, jobjectArray entries, jint pairCount, jboolean pretty
) {
    if (!entries || pairCount < 0) return nullptr;
    const jsize strCount = env->GetArrayLength(entries);
    if (env->ExceptionCheck() || strCount < 0) return nullptr;
    StringArrayVisitor visitor{env, entries, strCount};
    RustResponse response;
    const int status = sx_string_map_encode(
        static_cast<std::size_t>(pairCount),
        static_cast<std::size_t>(strCount),
        pretty == JNI_TRUE,
        visitConfigStoreString, &visitor, &response.value);
    if (status != kStatusOk) return nullptr;
    return copyResponseBytes(env, response.value);
}

// ─── 3. SkillStore ──────────────────────────────────────────────────────────

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeReadStringSetFile(
    JNIEnv* env, jobject, jbyteArray pathUtf8, jobject sink
) {
    return runReadFile(env, pathUtf8, sink, sx_string_set_read_file);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeDecodeStringSet(
    JNIEnv* env, jobject, jbyteArray bytes, jobject sink
) {
    return runDecodeBytes(env, bytes, sink, sx_string_set_decode);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeEncodeStringSet(
    JNIEnv* env, jobject, jobjectArray items, jboolean pretty
) {
    if (!items) return nullptr;
    const jsize count = env->GetArrayLength(items);
    if (env->ExceptionCheck() || count < 0) return nullptr;
    StringArrayVisitor visitor{env, items, count};
    RustResponse response;
    const int status = sx_string_set_encode(
        static_cast<std::size_t>(count),
        pretty == JNI_TRUE,
        visitConfigStoreString, &visitor, &response.value);
    if (status != kStatusOk) return nullptr;
    return copyResponseBytes(env, response.value);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeReadSkillOriginsFile(
    JNIEnv* env, jobject, jbyteArray pathUtf8, jobject sink
) {
    return runReadFile(env, pathUtf8, sink, sx_skill_origins_read_file);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeDecodeSkillOrigins(
    JNIEnv* env, jobject, jbyteArray bytes, jobject sink
) {
    return runDecodeBytes(env, bytes, sink, sx_skill_origins_decode);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeEncodeSkillOrigins(
    JNIEnv* env, jobject, jobjectArray strings, jlongArray ats, jboolean pretty
) {
    if (!strings || !ats) return nullptr;
    const jsize strCount = env->GetArrayLength(strings);
    const jsize atsLen = env->GetArrayLength(ats);
    if (env->ExceptionCheck() || strCount < 0 || atsLen < 0) return nullptr;
    try {
        SmallBuffer<jlong, 64> atsBuf;
        auto* atsPtr = atsBuf.prepare(static_cast<std::size_t>(atsLen));
        if (atsLen > 0) {
            env->GetLongArrayRegion(ats, 0, atsLen, atsPtr);
            if (env->ExceptionCheck()) return nullptr;
        }
        StringArrayVisitor visitor{env, strings, strCount};
        RustResponse response;
        const int status = sx_skill_origins_encode(
            reinterpret_cast<const std::int64_t*>(atsBuf.data()), atsBuf.size(),
            static_cast<std::size_t>(strCount), pretty == JNI_TRUE,
            visitConfigStoreString, &visitor, &response.value);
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

// ─── 4. UserProfile ─────────────────────────────────────────────────────────

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeReadProfileStateFile(
    JNIEnv* env, jobject, jbyteArray pathUtf8, jobject sink
) {
    return runReadFile(env, pathUtf8, sink, sx_profile_state_read_file);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeDecodeProfileState(
    JNIEnv* env, jobject, jbyteArray bytes, jobject sink
) {
    return runDecodeBytes(env, bytes, sink, sx_profile_state_decode);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeEncodeProfileState(
    JNIEnv* env, jobject, jlong lastProfileAt, jint profileTurnMark
) {
    RustResponse response;
    const int status = sx_profile_state_encode(
        static_cast<std::int64_t>(lastProfileAt),
        static_cast<std::int32_t>(profileTurnMark),
        &response.value);
    if (status != kStatusOk) return nullptr;
    return copyResponseBytes(env, response.value);
}

// ─── 5. DrawerOrderStore ────────────────────────────────────────────────────

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeReadDrawerOrderFile(
    JNIEnv* env, jobject, jbyteArray pathUtf8, jobject sink
) {
    return runReadFile(env, pathUtf8, sink, sx_drawer_order_read_file);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeDecodeDrawerOrder(
    JNIEnv* env, jobject, jbyteArray bytes, jobject sink
) {
    return runDecodeBytes(env, bytes, sink, sx_drawer_order_decode);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeEncodeDrawerOrder(
    JNIEnv* env, jobject, jobjectArray strings, jint pinnedCount, jint normalCount
) {
    if (!strings || pinnedCount < 0 || normalCount < 0) return nullptr;
    const jsize strCount = env->GetArrayLength(strings);
    if (env->ExceptionCheck() || strCount < 0) return nullptr;
    StringArrayVisitor visitor{env, strings, strCount};
    RustResponse response;
    const int status = sx_drawer_order_encode(
        static_cast<std::size_t>(pinnedCount),
        static_cast<std::size_t>(normalCount),
        static_cast<std::size_t>(strCount),
        visitConfigStoreString, &visitor, &response.value);
    if (status != kStatusOk) return nullptr;
    return copyResponseBytes(env, response.value);
}

// ─── 6. PerfMonitor ─────────────────────────────────────────────────────────

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeReadPerfRecordsFile(
    JNIEnv* env, jobject, jbyteArray pathUtf8, jobject sink
) {
    return runReadFile(env, pathUtf8, sink, sx_perf_records_read_file);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeDecodePerfRecords(
    JNIEnv* env, jobject, jbyteArray bytes, jobject sink
) {
    return runDecodeBytes(env, bytes, sink, sx_perf_records_decode);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeConfigStoresJni_nativeEncodePerfRecords(
    JNIEnv* env, jobject, jobjectArray conversationIds, jlongArray longs, jintArray ints
) {
    if (!conversationIds || !longs || !ints) return nullptr;
    const jsize strCount = env->GetArrayLength(conversationIds);
    const jsize longLen = env->GetArrayLength(longs);
    const jsize intLen = env->GetArrayLength(ints);
    if (env->ExceptionCheck() || strCount < 0 || longLen < 0 || intLen < 0) return nullptr;
    try {
        SmallBuffer<jlong, 256> longBuf;
        SmallBuffer<jint, 256> intBuf;
        auto* longPtr = longBuf.prepare(static_cast<std::size_t>(longLen));
        if (longLen > 0) {
            env->GetLongArrayRegion(longs, 0, longLen, longPtr);
            if (env->ExceptionCheck()) return nullptr;
        }
        auto* intPtr = intBuf.prepare(static_cast<std::size_t>(intLen));
        if (intLen > 0) {
            env->GetIntArrayRegion(ints, 0, intLen, intPtr);
            if (env->ExceptionCheck()) return nullptr;
        }
        StringArrayVisitor visitor{env, conversationIds, strCount};
        RustResponse response;
        const int status = sx_perf_records_encode(
            reinterpret_cast<const std::int64_t*>(longBuf.data()), longBuf.size(),
            reinterpret_cast<const std::int32_t*>(intBuf.data()), intBuf.size(),
            static_cast<std::size_t>(strCount),
            visitConfigStoreString, &visitor, &response.value);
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
