#include <jni.h>

#include <cstddef>
#include <cstdint>

extern "C" {
std::uint64_t sx_run_ledger_create(int max_rounds, int capacity);
void sx_run_ledger_release(std::uint64_t id);
int sx_run_ledger_record(
    std::uint64_t id,
    int step,
    std::uint64_t tool_id,
    std::uint8_t polling,
    const std::uint8_t* args_hash,
    const std::uint8_t* result_hash,
    std::uint8_t ok,
    std::int64_t at_ms);
int sx_run_ledger_pop_warning(std::uint64_t id, int* out_has, std::int64_t* out_reminder);
int sx_run_ledger_summary(std::uint64_t id, int* out_totals, std::int64_t* out_recent);
int sx_run_ledger_result_digest(
    std::uint8_t ok,
    std::uint8_t strip_job_list,
    const std::uint16_t* output,
    std::size_t output_len,
    std::uint8_t has_image,
    const std::uint16_t* image,
    std::size_t image_len,
    std::uint8_t* out_digest);
int sx_run_ledger_args_digest(
    const std::uint16_t* raw_json,
    std::size_t raw_len,
    std::uint8_t* out_digest);
}

namespace {
constexpr jsize kDigestSize = 32;

bool read_digest(JNIEnv* env, jbyteArray input, jbyte (&digest)[kDigestSize]) {
    if (input == nullptr || env->GetArrayLength(input) != kDigestSize) return false;
    env->GetByteArrayRegion(input, 0, kDigestSize, digest);
    return !env->ExceptionCheck();
}
}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_suixing_agent_agent_NativeRunLedgerJni_nativeCreate(
        JNIEnv*, jobject, jint maxRounds, jint capacity) {
    const auto id = sx_run_ledger_create(maxRounds, capacity);
    if (id == 0 || id > static_cast<std::uint64_t>(INT64_MAX)) {
        if (id != 0) sx_run_ledger_release(id);
        return 0;
    }
    return static_cast<jlong>(id);
}

extern "C" JNIEXPORT void JNICALL
Java_com_suixing_agent_agent_NativeRunLedgerJni_nativeRelease(JNIEnv*, jobject, jlong id) {
    if (id > 0) sx_run_ledger_release(static_cast<std::uint64_t>(id));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_agent_NativeRunLedgerJni_nativeRecord(
        JNIEnv* env, jobject, jlong id, jint step, jlong toolId, jboolean polling,
        jbyteArray argsHash, jbyteArray resultHash, jboolean ok, jlong atMs) {
    if (id <= 0 || toolId < 0) return 2;
    jbyte args[kDigestSize];
    jbyte result[kDigestSize];
    if (!read_digest(env, argsHash, args) || !read_digest(env, resultHash, result)) return 2;

    return sx_run_ledger_record(
        static_cast<std::uint64_t>(id),
        step,
        static_cast<std::uint64_t>(toolId),
        polling == JNI_TRUE ? 1 : 0,
        reinterpret_cast<const std::uint8_t*>(args),
        reinterpret_cast<const std::uint8_t*>(result),
        ok == JNI_TRUE ? 1 : 0,
        atMs);
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_suixing_agent_agent_NativeRunLedgerJni_nativePopWarning(JNIEnv* env, jobject, jlong id) {
    if (id <= 0) return nullptr;
    int has = 0;
    std::int64_t reminder[3] = {};
    if (sx_run_ledger_pop_warning(static_cast<std::uint64_t>(id), &has, reminder) != 0 || has == 0) {
        return nullptr;
    }
    auto result = env->NewLongArray(3);
    if (result) env->SetLongArrayRegion(result, 0, 3, reminder);
    return env->ExceptionCheck() ? nullptr : result;
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_suixing_agent_agent_NativeRunLedgerJni_nativeSummary(JNIEnv* env, jobject, jlong id) {
    if (id <= 0) return nullptr;
    int totals[3] = {};
    std::int64_t recent[12] = {};
    if (sx_run_ledger_summary(static_cast<std::uint64_t>(id), totals, recent) != 0) {
        return nullptr;
    }
    const int count = (totals[2] < 0 || totals[2] > 4) ? 0 : totals[2];
    const jsize outLen = static_cast<jsize>(3 + count * 3);
    std::int64_t packed[15] = {};
    packed[0] = totals[0];
    packed[1] = totals[1];
    packed[2] = count;
    for (int i = 0; i < count * 3; ++i) {
        packed[3 + i] = recent[i];
    }
    auto result = env->NewLongArray(outLen);
    if (result) env->SetLongArrayRegion(result, 0, outLen, packed);
    return env->ExceptionCheck() ? nullptr : result;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_agent_NativeRunLedgerJni_nativeResultDigest(
        JNIEnv* env, jobject, jboolean ok, jboolean stripJobList, jstring output, jstring image) {
    if (output == nullptr) return nullptr;
    const jsize outLen = env->GetStringLength(output);
    if (env->ExceptionCheck()) return nullptr;
    const jchar* outChars = nullptr;
    if (outLen > 0) {
        outChars = env->GetStringChars(output, nullptr);
        if (!outChars || env->ExceptionCheck()) {
            if (outChars) env->ReleaseStringChars(output, outChars);
            return nullptr;
        }
    }
    const bool hasImage = image != nullptr;
    jsize imgLen = 0;
    const jchar* imgChars = nullptr;
    if (hasImage) {
        imgLen = env->GetStringLength(image);
        if (env->ExceptionCheck()) {
            if (outChars) env->ReleaseStringChars(output, outChars);
            return nullptr;
        }
        if (imgLen > 0) {
            imgChars = env->GetStringChars(image, nullptr);
            if (!imgChars || env->ExceptionCheck()) {
                if (imgChars) env->ReleaseStringChars(image, imgChars);
                if (outChars) env->ReleaseStringChars(output, outChars);
                return nullptr;
            }
        }
    }

    std::uint8_t digest[kDigestSize];
    const int status = sx_run_ledger_result_digest(
        ok == JNI_TRUE ? 1 : 0,
        stripJobList == JNI_TRUE ? 1 : 0,
        reinterpret_cast<const std::uint16_t*>(outChars),
        static_cast<std::size_t>(outLen),
        hasImage ? 1 : 0,
        reinterpret_cast<const std::uint16_t*>(imgChars),
        static_cast<std::size_t>(imgLen),
        digest);

    if (imgChars) env->ReleaseStringChars(image, imgChars);
    if (outChars) env->ReleaseStringChars(output, outChars);
    if (status != 0) return nullptr;

    jbyteArray result = env->NewByteArray(kDigestSize);
    if (result) env->SetByteArrayRegion(result, 0, kDigestSize, reinterpret_cast<const jbyte*>(digest));
    return env->ExceptionCheck() ? nullptr : result;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_agent_NativeRunLedgerJni_nativeArgsDigest(
        JNIEnv* env, jobject, jstring rawJson) {
    if (rawJson == nullptr) return nullptr;
    const jsize len = env->GetStringLength(rawJson);
    if (env->ExceptionCheck() || len < 0 || len > 4 * 1024 * 1024) return nullptr;
    const jchar* chars = nullptr;
    if (len > 0) {
        chars = env->GetStringChars(rawJson, nullptr);
        if (!chars || env->ExceptionCheck()) {
            if (chars) env->ReleaseStringChars(rawJson, chars);
            return nullptr;
        }
    }
    std::uint8_t digest[kDigestSize];
    const int status = sx_run_ledger_args_digest(
        reinterpret_cast<const std::uint16_t*>(chars),
        static_cast<std::size_t>(len),
        digest);
    if (chars) env->ReleaseStringChars(rawJson, chars);
    if (status != 0) return nullptr;

    jbyteArray result = env->NewByteArray(kDigestSize);
    if (result) env->SetByteArrayRegion(result, 0, kDigestSize, reinterpret_cast<const jbyte*>(digest));
    return env->ExceptionCheck() ? nullptr : result;
}
