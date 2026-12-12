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

int sx_runtime_read_child_record(
    const std::uint8_t* path, std::size_t path_len, SearchBuffer* output);
int sx_runtime_decode_child_record(
    const std::uint8_t* bytes, std::size_t bytes_len, SearchBuffer* output);
int sx_runtime_encode_child_record(
    const std::int32_t* ints, std::size_t ints_len,
    const std::int64_t* longs, std::size_t longs_len,
    std::size_t string_count,
    VisitString visit_string, void* visit_ctx,
    SearchBuffer* output);

int sx_runtime_read_live_draft(
    const std::uint8_t* path, std::size_t path_len, SearchBuffer* output);
int sx_runtime_decode_live_draft(
    const std::uint8_t* bytes, std::size_t bytes_len, SearchBuffer* output);
int sx_runtime_encode_live_draft(
    const std::int32_t* ints, std::size_t ints_len,
    const std::int64_t* longs, std::size_t longs_len,
    std::size_t string_count,
    VisitString visit_string, void* visit_ctx,
    SearchBuffer* output);

int sx_runtime_read_message_list(
    const std::uint8_t* path, std::size_t path_len, SearchBuffer* output);
int sx_runtime_decode_message_list(
    const std::uint8_t* bytes, std::size_t bytes_len, SearchBuffer* output);
int sx_runtime_encode_message_list(
    const std::int32_t* ints, std::size_t ints_len,
    const std::int64_t* longs, std::size_t longs_len,
    std::size_t string_count,
    VisitString visit_string, void* visit_ctx,
    SearchBuffer* output);

int sx_runtime_read_terminal_list(
    const std::uint8_t* path, std::size_t path_len, SearchBuffer* output);
int sx_runtime_decode_terminal_list(
    const std::uint8_t* bytes, std::size_t bytes_len, SearchBuffer* output);
int sx_runtime_encode_terminal_list(
    const std::int32_t* ints, std::size_t ints_len,
    std::size_t string_count,
    VisitString visit_string, void* visit_ctx,
    SearchBuffer* output);

int sx_slash_parse_command_u16(
    const std::uint16_t* text, std::size_t len, std::int32_t* out_ranges);
int sx_slash_parse_json_object_u16(
    const std::uint16_t* text, std::size_t len, SearchBuffer* output);
int sx_slash_filter_commands_u16(
    const std::uint16_t* text, std::size_t text_len,
    std::size_t count, std::size_t limit, std::int32_t mode,
    VisitString visit_string, void* visit_ctx,
    SearchBuffer* output);
}

namespace {
constexpr int kStatusOk = 0;
constexpr int kStatusRequestError = 2;
constexpr int kStatusFallback = 4;
constexpr jsize kMaxPathBytes = 4096;
constexpr jsize kMaxInputBytes = 16 * 1024 * 1024;
constexpr std::size_t kMaxResponseBytes = 32 * 1024 * 1024;
constexpr jsize kStackStringUnits = 1024;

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

int visitRuntimeString(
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
    } else if (len <= kStackStringUnits) {
        jchar stackUnits[kStackStringUnits];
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
        if (chars == nullptr || state.env->ExceptionCheck()) {
            if (chars != nullptr) state.env->ReleaseStringChars(str, chars);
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
using EncodeIntLongStrFn = int (*)(
    const std::int32_t*, std::size_t,
    const std::int64_t*, std::size_t,
    std::size_t, VisitString, void*, SearchBuffer*);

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
    if (env->ExceptionCheck() || byteLen < 0 || byteLen > kMaxInputBytes) {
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

jbyteArray runEncodeIntLongStr(
    JNIEnv* env,
    jobjectArray strings,
    jintArray ints,
    jlongArray longs,
    EncodeIntLongStrFn fn
) {
    if (!strings || !ints || !longs) return nullptr;
    const jsize strCount = env->GetArrayLength(strings);
    const jsize intLen = env->GetArrayLength(ints);
    const jsize longLen = env->GetArrayLength(longs);
    if (env->ExceptionCheck() || strCount < 0 || intLen < 0 || longLen < 0) return nullptr;
    try {
        SmallBuffer<jint, 256> intBuf;
        SmallBuffer<jlong, 128> longBuf;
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
        const int status = fn(
            reinterpret_cast<const std::int32_t*>(intBuf.data()), intBuf.size(),
            reinterpret_cast<const std::int64_t*>(longBuf.data()), longBuf.size(),
            static_cast<std::size_t>(strCount),
            visitRuntimeString, &visitor, &response.value);
        if (status != kStatusOk || env->ExceptionCheck()) return nullptr;
        return copyResponseBytes(env, response.value);
    } catch (const std::bad_alloc&) {
        return nullptr;
    } catch (const std::exception&) {
        return nullptr;
    } catch (...) {
        return nullptr;
    }
}

template <typename Fn>
int withJavaStringU16(JNIEnv* env, jstring text, Fn&& fn) {
    if (text == nullptr) return kStatusRequestError;
    const jsize len = env->GetStringLength(text);
    if (env->ExceptionCheck() || len < 0) return kStatusFallback;
    if (len == 0) {
        return fn(nullptr, static_cast<std::size_t>(0));
    }
    if (len <= kStackStringUnits) {
        jchar stackUnits[kStackStringUnits];
        env->GetStringRegion(text, 0, len, stackUnits);
        if (env->ExceptionCheck()) return kStatusFallback;
        return fn(
            reinterpret_cast<const std::uint16_t*>(stackUnits),
            static_cast<std::size_t>(len));
    }
    const jchar* chars = env->GetStringChars(text, nullptr);
    if (chars == nullptr || env->ExceptionCheck()) {
        if (chars != nullptr) env->ReleaseStringChars(text, chars);
        return kStatusFallback;
    }
    const int status = fn(
        reinterpret_cast<const std::uint16_t*>(chars),
        static_cast<std::size_t>(len));
    env->ReleaseStringChars(text, chars);
    return status;
}
}  // namespace

// ─── 1. SubagentRecords: ChildRunRecord ─────────────────────────────────────

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeRuntimeWireJni_nativeReadChildRecord(
    JNIEnv* env, jobject, jbyteArray pathUtf8, jobject sink
) {
    return runReadFile(env, pathUtf8, sink, sx_runtime_read_child_record);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeRuntimeWireJni_nativeDecodeChildRecord(
    JNIEnv* env, jobject, jbyteArray bytes, jobject sink
) {
    return runDecodeBytes(env, bytes, sink, sx_runtime_decode_child_record);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeRuntimeWireJni_nativeEncodeChildRecord(
    JNIEnv* env, jobject, jobjectArray strings, jintArray ints, jlongArray longs
) {
    return runEncodeIntLongStr(env, strings, ints, longs, sx_runtime_encode_child_record);
}

// ─── 2. ChatRepository: LiveDraft & StoredMessage List ──────────────────────

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeRuntimeWireJni_nativeReadLiveDraft(
    JNIEnv* env, jobject, jbyteArray pathUtf8, jobject sink
) {
    return runReadFile(env, pathUtf8, sink, sx_runtime_read_live_draft);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeRuntimeWireJni_nativeDecodeLiveDraft(
    JNIEnv* env, jobject, jbyteArray bytes, jobject sink
) {
    return runDecodeBytes(env, bytes, sink, sx_runtime_decode_live_draft);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeRuntimeWireJni_nativeEncodeLiveDraft(
    JNIEnv* env, jobject, jobjectArray strings, jintArray ints, jlongArray longs
) {
    return runEncodeIntLongStr(env, strings, ints, longs, sx_runtime_encode_live_draft);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeRuntimeWireJni_nativeReadMessageList(
    JNIEnv* env, jobject, jbyteArray pathUtf8, jobject sink
) {
    return runReadFile(env, pathUtf8, sink, sx_runtime_read_message_list);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeRuntimeWireJni_nativeDecodeMessageList(
    JNIEnv* env, jobject, jbyteArray bytes, jobject sink
) {
    return runDecodeBytes(env, bytes, sink, sx_runtime_decode_message_list);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeRuntimeWireJni_nativeEncodeMessageList(
    JNIEnv* env, jobject, jobjectArray strings, jintArray ints, jlongArray longs
) {
    return runEncodeIntLongStr(env, strings, ints, longs, sx_runtime_encode_message_list);
}

// ─── 3. TerminalSessionManager: List<TerminalInfo> ──────────────────────────

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeRuntimeWireJni_nativeReadTerminalList(
    JNIEnv* env, jobject, jbyteArray pathUtf8, jobject sink
) {
    return runReadFile(env, pathUtf8, sink, sx_runtime_read_terminal_list);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeRuntimeWireJni_nativeDecodeTerminalList(
    JNIEnv* env, jobject, jbyteArray bytes, jobject sink
) {
    return runDecodeBytes(env, bytes, sink, sx_runtime_decode_terminal_list);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeRuntimeWireJni_nativeEncodeTerminalList(
    JNIEnv* env, jobject, jobjectArray strings, jintArray ints
) {
    if (!strings || !ints) return nullptr;
    const jsize strCount = env->GetArrayLength(strings);
    const jsize intLen = env->GetArrayLength(ints);
    if (env->ExceptionCheck() || strCount < 0 || intLen < 0) return nullptr;
    try {
        SmallBuffer<jint, 128> intBuf;
        auto* intPtr = intBuf.prepare(static_cast<std::size_t>(intLen));
        if (intLen > 0) {
            env->GetIntArrayRegion(ints, 0, intLen, intPtr);
            if (env->ExceptionCheck()) return nullptr;
        }
        StringArrayVisitor visitor{env, strings, strCount};
        RustResponse response;
        const int status = sx_runtime_encode_terminal_list(
            reinterpret_cast<const std::int32_t*>(intBuf.data()), intBuf.size(),
            static_cast<std::size_t>(strCount),
            visitRuntimeString, &visitor, &response.value);
        if (status != kStatusOk || env->ExceptionCheck()) return nullptr;
        return copyResponseBytes(env, response.value);
    } catch (const std::bad_alloc&) {
        return nullptr;
    } catch (const std::exception&) {
        return nullptr;
    } catch (...) {
        return nullptr;
    }
}

// ─── 4. SlashCommand Parsing, JSON Arguments & Filtering ────────────────────

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeRuntimeWireJni_nativeSlashParseCommand(
    JNIEnv* env, jobject, jstring text, jintArray outRanges
) {
    if (text == nullptr || outRanges == nullptr) return kStatusRequestError;
    const jsize outLen = env->GetArrayLength(outRanges);
    if (env->ExceptionCheck() || outLen < 4) return kStatusRequestError;

    std::int32_t ranges[4] = {0, 0, 0, 0};
    const int status = withJavaStringU16(env, text, [&](const std::uint16_t* ptr, std::size_t len) {
        return sx_slash_parse_command_u16(ptr, len, ranges);
    });
    if (status != kStatusOk) return status;

    jint jRanges[4] = {
        static_cast<jint>(ranges[0]),
        static_cast<jint>(ranges[1]),
        static_cast<jint>(ranges[2]),
        static_cast<jint>(ranges[3]),
    };
    env->SetIntArrayRegion(outRanges, 0, 4, jRanges);
    if (env->ExceptionCheck()) return kStatusFallback;
    return kStatusOk;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeRuntimeWireJni_nativeSlashParseJsonObject(
    JNIEnv* env, jobject, jstring text, jobject sink
) {
    if (text == nullptr || sink == nullptr) return kStatusRequestError;
    RustResponse response;
    const int status = withJavaStringU16(env, text, [&](const std::uint16_t* ptr, std::size_t len) {
        return sx_slash_parse_json_object_u16(ptr, len, &response.value);
    });
    if (status != kStatusOk) return status;
    return deliverDirectBuffer(env, sink, response.value);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeRuntimeWireJni_nativeSlashFilterCommands(
    JNIEnv* env, jobject, jstring text, jobjectArray names, jint limit, jint mode, jobject sink
) {
    if (text == nullptr || names == nullptr || sink == nullptr || limit < 0) {
        return kStatusRequestError;
    }
    const jsize count = env->GetArrayLength(names);
    if (env->ExceptionCheck() || count < 0) return kStatusFallback;

    StringArrayVisitor visitor{env, names, count};
    RustResponse response;
    const int status = withJavaStringU16(env, text, [&](const std::uint16_t* ptr, std::size_t len) {
        return sx_slash_filter_commands_u16(
            ptr,
            len,
            static_cast<std::size_t>(count),
            static_cast<std::size_t>(limit),
            static_cast<std::int32_t>(mode),
            visitRuntimeString,
            &visitor,
            &response.value);
    });
    if (status != kStatusOk) return status;
    return deliverDirectBuffer(env, sink, response.value);
}
