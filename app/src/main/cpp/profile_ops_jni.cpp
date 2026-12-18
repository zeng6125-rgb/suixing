#include <jni.h>

#include <array>
#include <cstddef>
#include <cstdint>
#include <new>
#include <vector>

extern "C" {
struct SearchBuffer {
    std::uint8_t* data;
    std::size_t len;
};
int sx_profile_ops(const std::uint8_t* request, std::size_t len, SearchBuffer* output);
int sx_profile_bullet_loss(const std::uint16_t* old_text, std::size_t old_len,
                           const std::uint16_t* next_text, std::size_t next_len,
                           std::int32_t* out_words, std::size_t out_len);
void sx_search_free(std::uint8_t* data, std::size_t len);
}

namespace {
constexpr std::size_t kMaxRequestBytes = 4 * 1024 * 1024;
constexpr std::size_t kMaxResponseBytes = 4 * 1024 * 1024;

void fail(JNIEnv* env, const char* type, const char* message) {
    if (env->ExceptionCheck()) return;
    jclass exception = env->FindClass(type);
    if (exception != nullptr) {
        env->ThrowNew(exception, message);
        env->DeleteLocalRef(exception);
    }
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

struct JStringChars {
    JNIEnv* env;
    jstring source;
    jchar stack[2048];
    const jchar* pinned = nullptr;
    const jchar* chars = nullptr;
    jsize len = 0;

    JStringChars(JNIEnv* e, jstring s)
        : env(e),
          source(s),
          len(s != nullptr ? e->GetStringLength(s) : 0) {
        if (s == nullptr || len <= 0 || e->ExceptionCheck()) return;
        if (len <= 2048) {
            e->GetStringRegion(s, 0, len, stack);
            if (!e->ExceptionCheck()) chars = stack;
        } else {
            pinned = e->GetStringChars(s, nullptr);
            if (!e->ExceptionCheck()) chars = pinned;
        }
    }

    JStringChars(const JStringChars&) = delete;
    JStringChars& operator=(const JStringChars&) = delete;

    ~JStringChars() {
        if (pinned != nullptr && source != nullptr) {
            env->ReleaseStringChars(source, pinned);
        }
    }
};
}  // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeProfileOpsJni_nativeExecute(
        JNIEnv* env, jobject, jbyteArray request) {
    if (request == nullptr) {
        fail(env, "java/io/IOException", "Missing native profile ops request.");
        return nullptr;
    }
    try {
        const auto length = env->GetArrayLength(request);
        if (env->ExceptionCheck()) return nullptr;
        if (length < 8) {
            fail(env, "java/io/IOException", "Invalid native profile ops request size.");
            return nullptr;
        }
        if (static_cast<std::size_t>(length) > kMaxRequestBytes) {
            return nullptr;
        }
        const auto byteLen = static_cast<std::size_t>(length);
        std::uint8_t stack[4096];
        std::vector<std::uint8_t> heap;
        std::uint8_t* ptr = stack;
        if (byteLen > sizeof(stack)) {
            heap.resize(byteLen);
            ptr = heap.data();
        }
        env->GetByteArrayRegion(request, 0, length, reinterpret_cast<jbyte*>(ptr));
        if (env->ExceptionCheck()) return nullptr;
        RustResponse response;
        const auto status = sx_profile_ops(ptr, byteLen, &response.value);
        if (status == 4) return nullptr;
        if (status != 0) {
            fail(env, "java/io/IOException", "Native profile ops execution failed.");
            return nullptr;
        }
        if (response.value.data == nullptr || response.value.len < 8 ||
            response.value.len > kMaxResponseBytes) {
            fail(env, "java/io/IOException", "Invalid native profile ops response buffer.");
            return nullptr;
        }
        const auto size = static_cast<jsize>(response.value.len);
        jbyteArray result = env->NewByteArray(size);
        if (result == nullptr || env->ExceptionCheck()) return nullptr;
        env->SetByteArrayRegion(
            result, 0, size, reinterpret_cast<const jbyte*>(response.value.data));
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(result);
            return nullptr;
        }
        return result;
    } catch (const std::bad_alloc&) {
        fail(env, "java/lang/OutOfMemoryError", "Unable to allocate native profile ops buffer.");
    } catch (...) {
        fail(env, "java/io/IOException", "Native profile ops bridge failed.");
    }
    return nullptr;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_suixing_agent_data_NativeProfileOpsJni_nativeBulletLoss(
        JNIEnv* env, jobject, jstring oldText, jstring nextText) {
    if (oldText == nullptr || nextText == nullptr) {
        fail(env, "java/lang/IllegalArgumentException", "Missing profile bullet loss input.");
        return -1;
    }
    JStringChars oldView(env, oldText);
    if (env->ExceptionCheck() || (oldView.len > 0 && oldView.chars == nullptr)) return -1;
    JStringChars nextView(env, nextText);
    if (env->ExceptionCheck() || (nextView.len > 0 && nextView.chars == nullptr)) return -1;

    std::array<std::int32_t, 2> words{};
    const int status = sx_profile_bullet_loss(
        reinterpret_cast<const std::uint16_t*>(oldView.chars),
        static_cast<std::size_t>(oldView.len),
        reinterpret_cast<const std::uint16_t*>(nextView.chars),
        static_cast<std::size_t>(nextView.len),
        words.data(),
        words.size());
    if (status == 4) return -1;
    if (status != 0 || words[0] < 0 || words[1] < 0 || words[1] > words[0]) {
        fail(
            env,
            "java/io/IOException",
            status == 3 ? "Native profile bullet loss panicked." : "Native profile bullet loss failed.");
        return -1;
    }
    return (static_cast<jlong>(static_cast<std::uint32_t>(words[0])) << 32) |
           static_cast<jlong>(static_cast<std::uint32_t>(words[1]));
}
