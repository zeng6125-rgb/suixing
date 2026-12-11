#include <jni.h>

#include <cstddef>
#include <cstdint>
#include <new>
#include <vector>

extern "C" {
struct SearchBuffer {
    std::uint8_t* data;
    std::size_t len;
};
void sx_search_free(std::uint8_t* data, std::size_t len);
using StringConsumer = int (*)(void*, const std::uint16_t*, std::size_t, bool);
using VisitString = int (*)(void*, std::size_t, StringConsumer, void*);

int sx_memory_read_file(
    const std::uint8_t* path_ptr,
    std::size_t path_len,
    const std::uint8_t* prev_sha256,
    bool has_prev_sha256,
    SearchBuffer* output);

int sx_memory_encode_and_hash(
    std::size_t count,
    const std::int64_t* updated_ats,
    VisitString visit_string,
    void* visit_ctx,
    std::uint8_t* digest_out,
    bool* has_unpaired_out,
    SearchBuffer* output);

int sx_subagent_project_summary(
    const std::uint8_t* bytes_ptr,
    std::size_t bytes_len,
    SearchBuffer* output);

int sx_subagent_scan_summaries(
    const std::uint8_t* dir_ptr,
    std::size_t dir_len,
    const std::uint8_t* expected_parent_ptr,
    std::size_t expected_parent_len,
    SearchBuffer* output);

int sx_subagent_project_usage(
    const std::uint8_t* path_ptr,
    std::size_t path_len,
    const std::uint8_t* expected_id_ptr,
    std::size_t expected_id_len,
    const std::uint8_t* expected_parent_ptr,
    std::size_t expected_parent_len,
    SearchBuffer* output);
}

namespace {
constexpr std::size_t kMaxPayloadBytes = 32 * 1024 * 1024;
constexpr jint kStatusOk = 0;
constexpr jint kStatusRequestError = 2;

struct RustResponse {
    SearchBuffer value{nullptr, 0};
    RustResponse() = default;
    RustResponse(const RustResponse&) = delete;
    RustResponse& operator=(const RustResponse&) = delete;
    ~RustResponse() {
        if (value.data != nullptr) {
            sx_search_free(value.data, value.len);
        }
    }
};

template <typename T, std::size_t StackCapacity>
struct SmallBuffer {
    T stack[StackCapacity];
    std::vector<T> heap;
    T* ptr = stack;
    std::size_t count = 0;

    T* prepare(std::size_t size) {
        count = size;
        if (size <= StackCapacity) {
            ptr = stack;
        } else {
            heap.resize(size);
            ptr = heap.data();
        }
        return ptr;
    }

    const T* data() const noexcept { return ptr; }
    std::size_t size() const noexcept { return count; }
};

void writeStatus(JNIEnv* env, jintArray statusOut, jint status) {
    if (statusOut == nullptr || env->ExceptionCheck()) return;
    if (env->GetArrayLength(statusOut) >= 1 && !env->ExceptionCheck()) {
        env->SetIntArrayRegion(statusOut, 0, 1, &status);
    }
}

bool copyByteArray(JNIEnv* env, jbyteArray array, SmallBuffer<std::uint8_t, 512>& dst, std::size_t maxBytes) {
    if (array == nullptr) return false;
    const jsize len = env->GetArrayLength(array);
    if (env->ExceptionCheck() || len < 0 || static_cast<std::size_t>(len) > maxBytes) {
        return false;
    }
    auto* out = dst.prepare(static_cast<std::size_t>(len));
    if (len > 0) {
        env->GetByteArrayRegion(array, 0, len, reinterpret_cast<jbyte*>(out));
        if (env->ExceptionCheck()) return false;
    }
    return true;
}

jbyteArray toJavaBytes(JNIEnv* env, const SearchBuffer& buf) {
    if (buf.data == nullptr || buf.len > kMaxPayloadBytes) return nullptr;
    const auto size = static_cast<jsize>(buf.len);
    jbyteArray result = env->NewByteArray(size);
    if (result == nullptr || env->ExceptionCheck()) return nullptr;
    if (size > 0) {
        env->SetByteArrayRegion(result, 0, size, reinterpret_cast<const jbyte*>(buf.data));
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(result);
            return nullptr;
        }
    }
    return result;
}

struct MemoryStringVisitor {
    JNIEnv* env;
    jobjectArray keys;
    jobjectArray values;
    jsize count;
};

int visitMemoryString(
    void* context,
    std::size_t index,
    StringConsumer consumer,
    void* consumerCtx) noexcept {
    auto& state = *static_cast<MemoryStringVisitor*>(context);
    const std::size_t pairIndex = index / 2;
    if (pairIndex >= static_cast<std::size_t>(state.count)) return kStatusRequestError;
    jobjectArray target = (index % 2 == 0) ? state.keys : state.values;
    jobject element = state.env->GetObjectArrayElement(target, static_cast<jsize>(pairIndex));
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
}  // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeMemorySubagentJni_nativeReadMemoryFile(
    JNIEnv* env, jobject, jbyteArray pathUtf8, jbyteArray prevSha256, jintArray statusOut) {
    try {
        SmallBuffer<std::uint8_t, 512> path;
        if (!copyByteArray(env, pathUtf8, path, 65536) || path.size() == 0) {
            writeStatus(env, statusOut, kStatusRequestError);
            return nullptr;
        }
        std::uint8_t prevDigest[32] = {};
        bool hasPrev = false;
        if (prevSha256 != nullptr) {
            const jsize prevLen = env->GetArrayLength(prevSha256);
            if (env->ExceptionCheck()) return nullptr;
            if (prevLen == 32) {
                env->GetByteArrayRegion(prevSha256, 0, 32, reinterpret_cast<jbyte*>(prevDigest));
                if (env->ExceptionCheck()) return nullptr;
                hasPrev = true;
            }
        }
        RustResponse response;
        const int status = sx_memory_read_file(
            path.data(), path.size(), hasPrev ? prevDigest : nullptr, hasPrev, &response.value);
        writeStatus(env, statusOut, static_cast<jint>(status));
        if (status != kStatusOk) return nullptr;
        return toJavaBytes(env, response.value);
    } catch (const std::bad_alloc&) {
        writeStatus(env, statusOut, 4);
        return nullptr;
    } catch (...) {
        writeStatus(env, statusOut, 4);
        return nullptr;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeMemorySubagentJni_nativeEncodeAndHashMemory(
    JNIEnv* env,
    jobject,
    jobjectArray keys,
    jobjectArray values,
    jlongArray updatedAts,
    jbyteArray digestOut,
    jintArray flagsOut) {
    if (keys == nullptr || values == nullptr || updatedAts == nullptr ||
        digestOut == nullptr || flagsOut == nullptr) {
        return nullptr;
    }
    try {
        const jsize count = env->GetArrayLength(keys);
        const jsize valCount = env->GetArrayLength(values);
        const jsize atCount = env->GetArrayLength(updatedAts);
        const jsize digestLen = env->GetArrayLength(digestOut);
        const jsize flagsLen = env->GetArrayLength(flagsOut);
        if (env->ExceptionCheck() || count < 0 || count != valCount || count != atCount ||
            digestLen != 32 || flagsLen < 1) {
            return nullptr;
        }
        SmallBuffer<jlong, 128> ats;
        auto* atsPtr = ats.prepare(static_cast<std::size_t>(count));
        if (count > 0) {
            env->GetLongArrayRegion(updatedAts, 0, count, atsPtr);
            if (env->ExceptionCheck()) return nullptr;
        }
        std::uint8_t digest[32] = {};
        bool hasUnpaired = false;
        MemoryStringVisitor visitor{env, keys, values, count};
        RustResponse response;
        const int status = sx_memory_encode_and_hash(
            static_cast<std::size_t>(count),
            count > 0 ? reinterpret_cast<const std::int64_t*>(ats.data()) : nullptr,
            visitMemoryString,
            &visitor,
            digest,
            &hasUnpaired,
            &response.value);
        if (status != kStatusOk || env->ExceptionCheck()) return nullptr;
        env->SetByteArrayRegion(digestOut, 0, 32, reinterpret_cast<const jbyte*>(digest));
        if (env->ExceptionCheck()) return nullptr;
        const jint flag = hasUnpaired ? 1 : 0;
        env->SetIntArrayRegion(flagsOut, 0, 1, &flag);
        if (env->ExceptionCheck()) return nullptr;
        return toJavaBytes(env, response.value);
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeMemorySubagentJni_nativeProjectSubagentSummary(
    JNIEnv* env, jobject, jbyteArray bytes, jintArray statusOut) {
    try {
        SmallBuffer<std::uint8_t, 512> input;
        if (!copyByteArray(env, bytes, input, kMaxPayloadBytes)) {
            writeStatus(env, statusOut, 4);
            return nullptr;
        }
        RustResponse response;
        const int status = sx_subagent_project_summary(input.data(), input.size(), &response.value);
        writeStatus(env, statusOut, static_cast<jint>(status));
        if (status != kStatusOk) return nullptr;
        return toJavaBytes(env, response.value);
    } catch (...) {
        writeStatus(env, statusOut, 4);
        return nullptr;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeMemorySubagentJni_nativeScanSubagentSummaries(
    JNIEnv* env, jobject, jbyteArray dirPathUtf8, jbyteArray parentChatIdUtf8, jintArray statusOut) {
    try {
        SmallBuffer<std::uint8_t, 512> dirPath;
        SmallBuffer<std::uint8_t, 512> parentId;
        if (!copyByteArray(env, dirPathUtf8, dirPath, 65536) || dirPath.size() == 0 ||
            !copyByteArray(env, parentChatIdUtf8, parentId, 65536)) {
            writeStatus(env, statusOut, kStatusRequestError);
            return nullptr;
        }
        RustResponse response;
        const int status = sx_subagent_scan_summaries(
            dirPath.data(), dirPath.size(), parentId.data(), parentId.size(), &response.value);
        writeStatus(env, statusOut, static_cast<jint>(status));
        if (status != kStatusOk) return nullptr;
        return toJavaBytes(env, response.value);
    } catch (...) {
        writeStatus(env, statusOut, 4);
        return nullptr;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeMemorySubagentJni_nativeProjectSubagentUsage(
    JNIEnv* env,
    jobject,
    jbyteArray pathUtf8,
    jbyteArray expectedIdUtf8,
    jbyteArray expectedParentIdUtf8,
    jintArray statusOut) {
    try {
        SmallBuffer<std::uint8_t, 512> path;
        SmallBuffer<std::uint8_t, 512> expectedId;
        SmallBuffer<std::uint8_t, 512> expectedParentId;
        if (!copyByteArray(env, pathUtf8, path, 65536) || path.size() == 0 ||
            !copyByteArray(env, expectedIdUtf8, expectedId, 65536) ||
            !copyByteArray(env, expectedParentIdUtf8, expectedParentId, 65536)) {
            writeStatus(env, statusOut, kStatusRequestError);
            return nullptr;
        }
        RustResponse response;
        const int status = sx_subagent_project_usage(
            path.data(),
            path.size(),
            expectedId.data(),
            expectedId.size(),
            expectedParentId.data(),
            expectedParentId.size(),
            &response.value);
        writeStatus(env, statusOut, static_cast<jint>(status));
        if (status != kStatusOk) return nullptr;
        return toJavaBytes(env, response.value);
    } catch (...) {
        writeStatus(env, statusOut, 4);
        return nullptr;
    }
}
