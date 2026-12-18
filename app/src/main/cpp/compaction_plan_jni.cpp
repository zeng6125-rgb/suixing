#include <jni.h>

#include <array>
#include <cstddef>
#include <cstdint>
#include <new>
#include <vector>

extern "C" {
int sx_compaction_plan(const std::uint8_t* request, std::size_t request_len,
                       std::int32_t* out_words, std::size_t out_len);
int sx_checked_summary(const std::uint16_t* text, std::size_t text_len,
                       const std::uint16_t* finish_reason, std::size_t finish_len,
                       bool has_finish_reason, std::int32_t source_chars,
                       std::int32_t* out_words, std::size_t out_len);
int sx_compaction_retry_allows(std::int32_t rows, std::int32_t chars, bool manual,
                               std::int32_t rejected_rows, std::int32_t rejected_chars);
}

namespace {
constexpr std::size_t kMaxProtocolBytes = 16 * 1024 * 1024;

void throwJava(JNIEnv* env, const char* type, const char* message) {
    if (env->ExceptionCheck()) return;
    jclass exception = env->FindClass(type);
    if (exception == nullptr) return;
    env->ThrowNew(exception, message);
    env->DeleteLocalRef(exception);
}

struct JStringChars {
    JNIEnv* env;
    jstring source;
    const jchar* chars;
    jsize len;

    JStringChars(JNIEnv* e, jstring s)
        : env(e),
          source(s),
          chars(s != nullptr ? e->GetStringChars(s, nullptr) : nullptr),
          len(s != nullptr ? e->GetStringLength(s) : 0) {}

    JStringChars(const JStringChars&) = delete;
    JStringChars& operator=(const JStringChars&) = delete;

    ~JStringChars() {
        if (chars != nullptr && source != nullptr) {
            env->ReleaseStringChars(source, chars);
        }
    }
};
}  // namespace

extern "C" JNIEXPORT jintArray JNICALL
Java_com_suixing_agent_agent_NativeCompactionPlanJni_nativePlan(
        JNIEnv* env, jobject, jbyteArray request) {
    if (request == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null compaction plan request.");
        return nullptr;
    }
    try {
        const jsize length = env->GetArrayLength(request);
        if (env->ExceptionCheck()) return nullptr;
        if (length < 16) {
            throwJava(env, "java/io/IOException", "Incomplete compaction plan request.");
            return nullptr;
        }
        if (static_cast<std::size_t>(length) > kMaxProtocolBytes) {
            return nullptr;
        }
        std::uint8_t stackBuf[4096];
        std::vector<std::uint8_t> heapBuf;
        std::uint8_t* ptr = stackBuf;
        if (static_cast<std::size_t>(length) > sizeof(stackBuf)) {
            heapBuf.resize(static_cast<std::size_t>(length));
            ptr = heapBuf.data();
        }
        env->GetByteArrayRegion(request, 0, length, reinterpret_cast<jbyte*>(ptr));
        if (env->ExceptionCheck()) return nullptr;
        std::array<std::int32_t, 5> words{};
        const int status = sx_compaction_plan(ptr, static_cast<std::size_t>(length), words.data(), words.size());
        if (status == 4) return nullptr;
        if (status != 0) {
            throwJava(
                env,
                status == 1 ? "java/util/concurrent/CancellationException" : "java/io/IOException",
                status == 3 ? "Native compaction plan panicked." : "Native compaction plan failed.");
            return nullptr;
        }
        jintArray result = env->NewIntArray(static_cast<jsize>(words.size()));
        if (result == nullptr || env->ExceptionCheck()) return nullptr;
        env->SetIntArrayRegion(
            result, 0, static_cast<jsize>(words.size()), reinterpret_cast<const jint*>(words.data()));
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(result);
            return nullptr;
        }
        return result;
    } catch (const std::bad_alloc&) {
        throwJava(env, "java/lang/OutOfMemoryError", "Unable to allocate compaction plan buffer.");
    } catch (...) {
        throwJava(env, "java/io/IOException", "Native compaction plan bridge failed.");
    }
    return nullptr;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_suixing_agent_agent_NativeCompactionPlanJni_nativeCheckedSummary(
        JNIEnv* env, jobject, jstring text, jstring finishReason, jint sourceChars) {
    if (text == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null summary text.");
        return nullptr;
    }
    JStringChars textView(env, text);
    if (env->ExceptionCheck() || (textView.len > 0 && textView.chars == nullptr)) return nullptr;
    JStringChars finishView(env, finishReason);
    if (env->ExceptionCheck() || (finishReason != nullptr && finishView.len > 0 && finishView.chars == nullptr)) {
        return nullptr;
    }
    std::array<std::int32_t, 4> words{};
    const int status = sx_checked_summary(
        reinterpret_cast<const std::uint16_t*>(textView.chars),
        static_cast<std::size_t>(textView.len),
        reinterpret_cast<const std::uint16_t*>(finishView.chars),
        static_cast<std::size_t>(finishView.len),
        finishReason != nullptr,
        sourceChars,
        words.data(),
        words.size());
    if (status == 4) return nullptr;
    if (status != 0) {
        throwJava(
            env,
            "java/io/IOException",
            status == 3 ? "Native checked summary panicked." : "Native checked summary failed.");
        return nullptr;
    }
    jintArray result = env->NewIntArray(static_cast<jsize>(words.size()));
    if (result == nullptr || env->ExceptionCheck()) return nullptr;
    env->SetIntArrayRegion(
        result, 0, static_cast<jsize>(words.size()), reinterpret_cast<const jint*>(words.data()));
    if (env->ExceptionCheck()) {
        env->DeleteLocalRef(result);
        return nullptr;
    }
    return result;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_suixing_agent_agent_NativeCompactionPlanJni_nativeRetryAllows(
        JNIEnv*, jobject, jint rows, jint chars, jboolean manual,
        jint rejectedRows, jint rejectedChars) {
    return sx_compaction_retry_allows(
        rows, chars, manual == JNI_TRUE, rejectedRows, rejectedChars) != 0 ? JNI_TRUE : JNI_FALSE;
}
