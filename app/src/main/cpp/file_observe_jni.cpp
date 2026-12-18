#include <jni.h>

#include <cstddef>
#include <cstdint>
#include <exception>
#include <limits>
#include <new>
#include <vector>

extern "C" {
struct SearchBuffer {
    std::uint8_t* data;
    std::size_t len;
};
int sx_file_obs_begin(const std::uint8_t* request, std::size_t len, std::int32_t max_entries,
                      std::uint8_t force_limited, std::uint64_t* out_handle);
void sx_file_obs_release(std::uint64_t id);
int sx_file_obs_finish(std::uint64_t id, std::uint8_t overlapping, SearchBuffer* output);
int sx_file_extract_observed_literals(const std::uint16_t* command, std::size_t len,
                                      SearchBuffer* output);
int sx_file_has_no_parent_segment(const std::uint16_t* path, std::size_t len);
int sx_file_revision_of(const std::uint16_t* text, std::size_t len,
                        std::uint16_t* out_units, std::size_t* out_len);
int sx_shell_is_valid_package_name(const std::uint16_t* pkg, std::size_t len);
void sx_search_free(std::uint8_t* data, std::size_t len);
}

namespace {
constexpr jsize kMaxRequestBytes = 256 * 1024;
constexpr jsize kMaxPathUnits = 4 * 1024 * 1024;
constexpr std::size_t kMaxResponseBytes = 16 * 1024 * 1024;
static_assert(sizeof(jchar) == sizeof(std::uint16_t));

struct RustResponse {
    SearchBuffer value{nullptr, 0};
    RustResponse() = default;
    RustResponse(const RustResponse&) = delete;
    RustResponse& operator=(const RustResponse&) = delete;
    ~RustResponse() {
        if (value.data != nullptr) sx_search_free(value.data, value.len);
    }
};

template <std::size_t StackCap>
bool loadUtf16(JNIEnv* env, jstring str, jchar (&stack)[StackCap], std::vector<jchar>& heap,
               const std::uint16_t*& outPtr, std::size_t& outLen) {
    if (str == nullptr || env->ExceptionCheck()) return false;
    const jsize length = env->GetStringLength(str);
    if (env->ExceptionCheck() || length < 0 || length > kMaxPathUnits) return false;
    outLen = static_cast<std::size_t>(length);
    if (outLen == 0) {
        outPtr = reinterpret_cast<const std::uint16_t*>(stack);
        return true;
    }
    jchar* dst = stack;
    if (outLen > StackCap) {
        heap.resize(outLen);
        dst = heap.data();
    }
    env->GetStringRegion(str, 0, length, dst);
    if (env->ExceptionCheck()) return false;
    outPtr = reinterpret_cast<const std::uint16_t*>(dst);
    return true;
}

bool readU32Le(const std::uint8_t* data, std::size_t len, std::size_t& pos, std::uint32_t& out) {
    if (len - pos < 4) return false;
    out = static_cast<std::uint32_t>(data[pos]) |
          (static_cast<std::uint32_t>(data[pos + 1]) << 8) |
          (static_cast<std::uint32_t>(data[pos + 2]) << 16) |
          (static_cast<std::uint32_t>(data[pos + 3]) << 24);
    pos += 4;
    return true;
}
}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_suixing_agent_tools_NativeFileObservationJni_nativeBegin(
        JNIEnv* env, jobject, jbyteArray request, jint maxEntries, jboolean forceLimited) {
    if (request == nullptr || maxEntries <= 0 || env->ExceptionCheck()) return 0;
    try {
        const jsize size = env->GetArrayLength(request);
        if (env->ExceptionCheck() || size < 8 || size > kMaxRequestBytes) return 0;
        const auto byteCount = static_cast<std::size_t>(size);
        std::uint8_t stack[4096];
        std::vector<std::uint8_t> heap;
        std::uint8_t* ptr = stack;
        if (byteCount > sizeof(stack)) {
            heap.resize(byteCount);
            ptr = heap.data();
        }
        env->GetByteArrayRegion(request, 0, size, reinterpret_cast<jbyte*>(ptr));
        if (env->ExceptionCheck()) return 0;
        std::uint64_t handle = 0;
        const int status = sx_file_obs_begin(
                ptr, byteCount, maxEntries, forceLimited == JNI_TRUE ? 1 : 0, &handle);
        if (status != 0 || handle == 0 ||
            handle > static_cast<std::uint64_t>(std::numeric_limits<jlong>::max())) {
            if (handle != 0) sx_file_obs_release(handle);
            return 0;
        }
        return static_cast<jlong>(handle);
    } catch (...) {
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_suixing_agent_tools_NativeFileObservationJni_nativeRelease(
        JNIEnv*, jobject, jlong handle) {
    if (handle > 0) sx_file_obs_release(static_cast<std::uint64_t>(handle));
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_tools_NativeFileObservationJni_nativeFinish(
        JNIEnv* env, jobject, jlong handle, jboolean overlapping) {
    if (handle <= 0 || env->ExceptionCheck()) return nullptr;
    try {
        RustResponse response;
        const int status = sx_file_obs_finish(
                static_cast<std::uint64_t>(handle),
                overlapping == JNI_TRUE ? 1 : 0,
                &response.value);
        if (status != 0 || response.value.data == nullptr || response.value.len < 12 ||
            response.value.len > kMaxResponseBytes) {
            return nullptr;
        }
        const auto size = static_cast<jsize>(response.value.len);
        jbyteArray out = env->NewByteArray(size);
        if (out == nullptr || env->ExceptionCheck()) return nullptr;
        env->SetByteArrayRegion(out, 0, size,
                                reinterpret_cast<const jbyte*>(response.value.data));
        return env->ExceptionCheck() ? nullptr : out;
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_suixing_agent_tools_NativeFilePathOpsJni_nativeExtractObservedLiterals(
        JNIEnv* env, jobject, jstring command) {
    try {
        jchar stack[1024];
        std::vector<jchar> heap;
        const std::uint16_t* ptr = nullptr;
        std::size_t len = 0;
        if (!loadUtf16(env, command, stack, heap, ptr, len)) return nullptr;
        RustResponse response;
        if (sx_file_extract_observed_literals(ptr, len, &response.value) != 0) return nullptr;
        const auto& buf = response.value;
        if (buf.len < 4 || buf.len > kMaxResponseBytes || buf.data == nullptr) return nullptr;
        std::size_t pos = 0;
        std::uint32_t count = 0;
        if (!readU32Le(buf.data, buf.len, pos, count) || count > 8) return nullptr;
        jclass stringClass = env->FindClass("java/lang/String");
        if (stringClass == nullptr || env->ExceptionCheck()) return nullptr;
        jobjectArray result = env->NewObjectArray(static_cast<jsize>(count), stringClass, nullptr);
        env->DeleteLocalRef(stringClass);
        if (result == nullptr || env->ExceptionCheck()) return nullptr;
        jchar scratchStack[256];
        std::vector<jchar> scratch;
        for (std::uint32_t i = 0; i < count; ++i) {
            std::uint32_t unitLen = 0;
            if (!readU32Le(buf.data, buf.len, pos, unitLen)) {
                env->DeleteLocalRef(result);
                return nullptr;
            }
            const std::size_t byteLen = static_cast<std::size_t>(unitLen) * 2;
            if (buf.len - pos < byteLen) {
                env->DeleteLocalRef(result);
                return nullptr;
            }
            jstring item = nullptr;
            if (unitLen == 0) {
                const jchar empty = 0;
                item = env->NewString(&empty, 0);
            } else {
                jchar* dst = scratchStack;
                if (unitLen > 256) {
                    scratch.resize(unitLen);
                    dst = scratch.data();
                }
                for (std::uint32_t u = 0; u < unitLen; ++u) {
                    dst[u] = static_cast<jchar>(
                        static_cast<std::uint16_t>(buf.data[pos + u * 2]) |
                        (static_cast<std::uint16_t>(buf.data[pos + u * 2 + 1]) << 8));
                }
                item = env->NewString(dst, static_cast<jsize>(unitLen));
            }
            pos += byteLen;
            if (item == nullptr || env->ExceptionCheck()) {
                env->DeleteLocalRef(result);
                return nullptr;
            }
            env->SetObjectArrayElement(result, static_cast<jsize>(i), item);
            env->DeleteLocalRef(item);
            if (env->ExceptionCheck()) {
                env->DeleteLocalRef(result);
                return nullptr;
            }
        }
        if (pos != buf.len) {
            env->DeleteLocalRef(result);
            return nullptr;
        }
        return result;
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_tools_NativeFilePathOpsJni_nativeHasNoParentSegment(
        JNIEnv* env, jobject, jstring path) {
    try {
        jchar stack[512];
        std::vector<jchar> heap;
        const std::uint16_t* ptr = nullptr;
        std::size_t len = 0;
        if (!loadUtf16(env, path, stack, heap, ptr, len)) return -1;
        return static_cast<jint>(sx_file_has_no_parent_segment(ptr, len));
    } catch (...) {
        return -1;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_suixing_agent_tools_NativeFilePathOpsJni_nativeRevisionOf(
        JNIEnv* env, jobject, jstring text) {
    try {
        jchar stack[1024];
        std::vector<jchar> heap;
        const std::uint16_t* ptr = nullptr;
        std::size_t len = 0;
        if (!loadUtf16(env, text, stack, heap, ptr, len)) return nullptr;
        std::uint16_t outUnits[20];
        std::size_t outLen = 0;
        if (sx_file_revision_of(ptr, len, outUnits, &outLen) != 0 || outLen > 20) return nullptr;
        return env->NewString(reinterpret_cast<const jchar*>(outUnits), static_cast<jsize>(outLen));
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_tools_NativeFilePathOpsJni_nativeIsValidPackageName(
        JNIEnv* env, jobject, jstring pkg) {
    try {
        jchar stack[256];
        std::vector<jchar> heap;
        const std::uint16_t* ptr = nullptr;
        std::size_t len = 0;
        if (!loadUtf16(env, pkg, stack, heap, ptr, len)) return -1;
        return static_cast<jint>(sx_shell_is_valid_package_name(ptr, len));
    } catch (...) {
        return -1;
    }
}
