#include <jni.h>

#include <cstddef>
#include <cstdint>
#include <vector>

extern "C" {
struct SearchBuffer {
    std::uint8_t* data;
    std::size_t len;
};
void sx_search_free(std::uint8_t* data, std::size_t len);
int sx_chat_meta_scan_dir(const std::uint8_t* dir_path, std::size_t dir_len, SearchBuffer* output);
int sx_chat_meta_stat(const std::uint8_t* path, std::size_t path_len, std::int64_t* out_fields);
int sx_chat_meta_decode(const std::uint8_t* input, std::size_t input_len, SearchBuffer* output);
using StringConsumer = int (*)(void*, const std::uint16_t*, std::size_t, bool);
using VisitString = int (*)(void*, std::size_t, StringConsumer, void*);
int sx_chat_meta_encode(
    const std::int32_t* ints, std::size_t ints_len,
    const std::int64_t* longs, std::size_t longs_len,
    std::size_t string_count,
    VisitString visit_string, void* visit_ctx,
    SearchBuffer* output);
}

namespace {
constexpr jsize kMaxPathBytes = 4096;
constexpr jsize kMaxMetaBytes = 4 * 1024 * 1024;
constexpr std::size_t kMaxEncodeBytes = 16 * 1024 * 1024;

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

bool deliverDirectBuffer(JNIEnv* env, jobject sink, const SearchBuffer& buf) {
    if (sink == nullptr || (buf.len > 0 && buf.data == nullptr)) {
        return false;
    }
    jclass cls = env->GetObjectClass(sink);
    if (cls == nullptr || env->ExceptionCheck()) return false;
    jmethodID accept = env->GetMethodID(cls, "accept", "(Ljava/nio/ByteBuffer;)V");
    env->DeleteLocalRef(cls);
    if (accept == nullptr || env->ExceptionCheck()) return false;

    // Rust owns `buf.data` until the synchronous `accept(ByteBuffer)` call returns.
    jobject direct = env->NewDirectByteBuffer(buf.data, static_cast<jlong>(buf.len));
    if (direct == nullptr || env->ExceptionCheck()) return false;
    env->CallVoidMethod(sink, accept, direct);
    env->DeleteLocalRef(direct);
    return !env->ExceptionCheck();
}

struct StringArrayVisitor {
    JNIEnv* env;
    jobjectArray strings;
    jsize count;
};

int visitMetaString(
    void* context, std::size_t index, StringConsumer consumer, void* consumerCtx
) noexcept {
    auto& state = *static_cast<StringArrayVisitor*>(context);
    if (index >= static_cast<std::size_t>(state.count)) return 2;
    jobject element = state.env->GetObjectArrayElement(state.strings, static_cast<jsize>(index));
    if (state.env->ExceptionCheck()) return 2;
    if (element == nullptr) {
        return consumer(consumerCtx, nullptr, 0, true);
    }
    auto str = static_cast<jstring>(element);
    const jsize len = state.env->GetStringLength(str);
    if (state.env->ExceptionCheck()) {
        state.env->DeleteLocalRef(element);
        return 2;
    }
    int status = 0;
    if (len == 0) {
        status = consumer(consumerCtx, nullptr, 0, false);
    } else if (len <= 1024) {
        jchar stackUnits[1024];
        state.env->GetStringRegion(str, 0, len, stackUnits);
        if (state.env->ExceptionCheck()) {
            state.env->DeleteLocalRef(element);
            return 2;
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
            return 2;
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
}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeChatMetaJni_nativeScanDir(
    JNIEnv* env, jobject, jbyteArray dirUtf8, jobject sink
) {
    if (dirUtf8 == nullptr || sink == nullptr) return 4;
    const jsize dirLen = env->GetArrayLength(dirUtf8);
    if (env->ExceptionCheck() || dirLen <= 0 || dirLen > kMaxPathBytes) return 4;
    std::uint8_t pathBuf[kMaxPathBytes];
    env->GetByteArrayRegion(dirUtf8, 0, dirLen, reinterpret_cast<jbyte*>(pathBuf));
    if (env->ExceptionCheck()) return 4;

    RustBuffer output;
    const int status = sx_chat_meta_scan_dir(
        pathBuf, static_cast<std::size_t>(dirLen), &output.value);
    if (status != 0) {
        return static_cast<jint>(status);
    }
    return deliverDirectBuffer(env, sink, output.value) ? 0 : 4;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeChatMetaJni_nativeStat(
    JNIEnv* env, jobject, jbyteArray pathUtf8, jlongArray outFields
) {
    if (pathUtf8 == nullptr || outFields == nullptr) return 4;
    const jsize pathLen = env->GetArrayLength(pathUtf8);
    const jsize outLen = env->GetArrayLength(outFields);
    if (env->ExceptionCheck() || pathLen <= 0 || pathLen > kMaxPathBytes || outLen < 6) return 4;
    std::uint8_t pathBuf[kMaxPathBytes];
    env->GetByteArrayRegion(pathUtf8, 0, pathLen, reinterpret_cast<jbyte*>(pathBuf));
    if (env->ExceptionCheck()) return 4;

    std::int64_t fields[6] = {0, 0, 0, 0, 0, 0};
    const int status = sx_chat_meta_stat(pathBuf, static_cast<std::size_t>(pathLen), fields);
    if (status != 0) {
        return static_cast<jint>(status);
    }
    jlong jfields[6];
    for (int i = 0; i < 6; ++i) {
        jfields[i] = static_cast<jlong>(fields[i]);
    }
    env->SetLongArrayRegion(outFields, 0, 6, jfields);
    return env->ExceptionCheck() ? 4 : 0;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_suixing_agent_data_NativeChatMetaJni_nativeDecode(
    JNIEnv* env, jobject, jbyteArray bytes, jobject sink
) {
    if (bytes == nullptr || sink == nullptr) return JNI_FALSE;
    const jsize len = env->GetArrayLength(bytes);
    if (env->ExceptionCheck() || len < 0 || len > kMaxMetaBytes) return JNI_FALSE;
    SmallBuffer<std::uint8_t, 8192> input;
    auto* ptr = input.prepare(static_cast<std::size_t>(len));
    if (len > 0) {
        env->GetByteArrayRegion(bytes, 0, len, reinterpret_cast<jbyte*>(ptr));
        if (env->ExceptionCheck()) return JNI_FALSE;
    }

    RustBuffer output;
    const int status = sx_chat_meta_decode(input.data(), input.size(), &output.value);
    if (status != 0) {
        return JNI_FALSE;
    }
    return deliverDirectBuffer(env, sink, output.value) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeChatMetaJni_nativeEncode(
    JNIEnv* env, jobject, jobjectArray strings, jintArray ints, jlongArray longs
) {
    if (strings == nullptr || ints == nullptr || longs == nullptr) return nullptr;
    const jsize strCount = env->GetArrayLength(strings);
    const jsize intLen = env->GetArrayLength(ints);
    const jsize longLen = env->GetArrayLength(longs);
    if (env->ExceptionCheck() || strCount < 8 || intLen < 13 || longLen < 9) return nullptr;

    SmallBuffer<jint, 64> intBuf;
    SmallBuffer<jlong, 32> longBuf;
    auto* intPtr = intBuf.prepare(static_cast<std::size_t>(intLen));
    env->GetIntArrayRegion(ints, 0, intLen, intPtr);
    if (env->ExceptionCheck()) return nullptr;
    auto* longPtr = longBuf.prepare(static_cast<std::size_t>(longLen));
    env->GetLongArrayRegion(longs, 0, longLen, longPtr);
    if (env->ExceptionCheck()) return nullptr;

    StringArrayVisitor visitor{env, strings, strCount};
    RustBuffer output;
    const int status = sx_chat_meta_encode(
        reinterpret_cast<const std::int32_t*>(intBuf.data()), intBuf.size(),
        reinterpret_cast<const std::int64_t*>(longBuf.data()), longBuf.size(),
        static_cast<std::size_t>(strCount),
        visitMetaString, &visitor, &output.value);
    if (status != 0 || output.value.len > kMaxEncodeBytes ||
        (output.value.len > 0 && output.value.data == nullptr)) {
        return nullptr;
    }
    const auto size = static_cast<jsize>(output.value.len);
    jbyteArray result = env->NewByteArray(size);
    if (result == nullptr || env->ExceptionCheck()) return nullptr;
    if (size > 0) {
        env->SetByteArrayRegion(
            result, 0, size, reinterpret_cast<const jbyte*>(output.value.data));
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(result);
            return nullptr;
        }
    }
    return result;
}
