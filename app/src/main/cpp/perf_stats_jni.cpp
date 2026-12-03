#include <jni.h>

#include <array>
#include <cstddef>
#include <cstdint>
#include <new>
#include <vector>

extern "C" {
int sx_perf_stats(const std::int64_t* longs, const std::int32_t* ints, std::size_t count,
                  std::int32_t mode, std::int64_t* out_words, std::size_t out_len);
int sx_perf_percentile(const std::int64_t* values, std::size_t len, double p,
                       std::int64_t* out_value);
std::int64_t sx_tps_decode_ms(std::int64_t elapsed_ms, std::int64_t first_token_ms);
double sx_tps_of(std::int32_t output_tokens, std::int64_t decode_ms);
std::int64_t sx_tps_format_code(double tps);
std::int64_t sx_tps_label_code(std::int32_t output_tokens, std::int64_t elapsed_ms,
                               std::int64_t first_token_ms);
}

namespace {
constexpr jsize kStackRecords = 256;
constexpr jint kModeSummary = 1;
constexpr jint kModeHealth = 2;

void throwJava(JNIEnv* env, const char* type, const char* message) {
    if (env->ExceptionCheck()) return;
    jclass exception = env->FindClass(type);
    if (exception == nullptr) return;
    env->ThrowNew(exception, message);
    env->DeleteLocalRef(exception);
}
}  // namespace

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_suixing_agent_data_NativePerfStatsJni_nativeAggregate(
        JNIEnv* env, jobject, jlongArray longs, jintArray ints, jint count, jint mode) {
    if (longs == nullptr || ints == nullptr || count < 0) {
        throwJava(env, "java/lang/IllegalArgumentException", "Invalid perf stats inputs.");
        return nullptr;
    }
    const jsize outCount = (mode == kModeSummary) ? 4 : (mode == kModeHealth ? 8 : -1);
    if (outCount < 0) {
        throwJava(env, "java/lang/IllegalArgumentException", "Invalid perf stats mode.");
        return nullptr;
    }
    try {
        const jsize longsLen = env->GetArrayLength(longs);
        if (env->ExceptionCheck()) return nullptr;
        const jsize intsLen = env->GetArrayLength(ints);
        if (env->ExceptionCheck()) return nullptr;
        if (static_cast<std::int64_t>(longsLen) < static_cast<std::int64_t>(count) * 2 ||
            static_cast<std::int64_t>(intsLen) < static_cast<std::int64_t>(count) * 3) {
            throwJava(env, "java/lang/IllegalArgumentException", "Truncated perf stats arrays.");
            return nullptr;
        }
        std::array<std::int64_t, 8> outBuf{};
        int status = 0;
        if (count == 0) {
            status = sx_perf_stats(
                nullptr, nullptr, 0, mode, outBuf.data(), static_cast<std::size_t>(outCount));
        } else if (count <= kStackRecords) {
            std::array<jlong, kStackRecords * 2> longStack{};
            std::array<jint, kStackRecords * 3> intStack{};
            env->GetLongArrayRegion(longs, 0, count * 2, longStack.data());
            if (env->ExceptionCheck()) return nullptr;
            env->GetIntArrayRegion(ints, 0, count * 3, intStack.data());
            if (env->ExceptionCheck()) return nullptr;
            status = sx_perf_stats(
                reinterpret_cast<const std::int64_t*>(longStack.data()),
                reinterpret_cast<const std::int32_t*>(intStack.data()),
                static_cast<std::size_t>(count),
                mode,
                outBuf.data(),
                static_cast<std::size_t>(outCount));
        } else {
            std::vector<jlong> longHeap(static_cast<std::size_t>(count) * 2);
            std::vector<jint> intHeap(static_cast<std::size_t>(count) * 3);
            env->GetLongArrayRegion(longs, 0, count * 2, longHeap.data());
            if (env->ExceptionCheck()) return nullptr;
            env->GetIntArrayRegion(ints, 0, count * 3, intHeap.data());
            if (env->ExceptionCheck()) return nullptr;
            status = sx_perf_stats(
                reinterpret_cast<const std::int64_t*>(longHeap.data()),
                reinterpret_cast<const std::int32_t*>(intHeap.data()),
                static_cast<std::size_t>(count),
                mode,
                outBuf.data(),
                static_cast<std::size_t>(outCount));
        }
        if (status == 4) return nullptr;
        if (status != 0) {
            throwJava(env, "java/io/IOException",
                      status == 3 ? "Native perf stats panicked." : "Native perf stats failed.");
            return nullptr;
        }
        jlongArray result = env->NewLongArray(outCount);
        if (result == nullptr || env->ExceptionCheck()) return nullptr;
        env->SetLongArrayRegion(
            result, 0, outCount, reinterpret_cast<const jlong*>(outBuf.data()));
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(result);
            return nullptr;
        }
        return result;
    } catch (const std::bad_alloc&) {
        throwJava(env, "java/lang/OutOfMemoryError", "Unable to allocate perf stats buffer.");
    } catch (...) {
        throwJava(env, "java/io/IOException", "Native perf stats bridge failed.");
    }
    return nullptr;
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_suixing_agent_data_NativePerfStatsJni_nativePercentile(
        JNIEnv* env, jobject, jlongArray values, jint count, jdouble p) {
    if (values == nullptr || count < 0) {
        throwJava(env, "java/lang/IllegalArgumentException", "Invalid perf percentile inputs.");
        return nullptr;
    }
    try {
        const jsize len = env->GetArrayLength(values);
        if (env->ExceptionCheck()) return nullptr;
        if (len < count) {
            throwJava(env, "java/lang/IllegalArgumentException", "Truncated perf percentile values.");
            return nullptr;
        }
        std::int64_t outValue = 0;
        int status = 0;
        if (count == 0) {
            status = sx_perf_percentile(nullptr, 0, p, &outValue);
        } else if (count <= kStackRecords) {
            std::array<jlong, kStackRecords> stackVals{};
            env->GetLongArrayRegion(values, 0, count, stackVals.data());
            if (env->ExceptionCheck()) return nullptr;
            status = sx_perf_percentile(
                reinterpret_cast<const std::int64_t*>(stackVals.data()),
                static_cast<std::size_t>(count),
                p,
                &outValue);
        } else {
            std::vector<jlong> heapVals(static_cast<std::size_t>(count));
            env->GetLongArrayRegion(values, 0, count, heapVals.data());
            if (env->ExceptionCheck()) return nullptr;
            status = sx_perf_percentile(
                reinterpret_cast<const std::int64_t*>(heapVals.data()),
                static_cast<std::size_t>(count),
                p,
                &outValue);
        }
        if (status == 4) return nullptr;
        if (status != 0) {
            throwJava(env, "java/io/IOException", "Native perf percentile failed.");
            return nullptr;
        }
        jlongArray result = env->NewLongArray(1);
        if (result == nullptr || env->ExceptionCheck()) return nullptr;
        const jlong boxed = static_cast<jlong>(outValue);
        env->SetLongArrayRegion(result, 0, 1, &boxed);
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(result);
            return nullptr;
        }
        return result;
    } catch (const std::bad_alloc&) {
        throwJava(env, "java/lang/OutOfMemoryError", "Unable to allocate perf percentile buffer.");
    } catch (...) {
        throwJava(env, "java/io/IOException", "Native perf percentile bridge failed.");
    }
    return nullptr;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_suixing_agent_data_NativePerfStatsJni_nativeTpsDecodeMs(
        JNIEnv*, jobject, jlong elapsedMs, jlong firstTokenMs) {
    return static_cast<jlong>(
        sx_tps_decode_ms(static_cast<std::int64_t>(elapsedMs), static_cast<std::int64_t>(firstTokenMs)));
}

extern "C" JNIEXPORT jdouble JNICALL
Java_com_suixing_agent_data_NativePerfStatsJni_nativeTpsOf(
        JNIEnv*, jobject, jint outputTokens, jlong decodeMs) {
    return static_cast<jdouble>(
        sx_tps_of(static_cast<std::int32_t>(outputTokens), static_cast<std::int64_t>(decodeMs)));
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_suixing_agent_data_NativePerfStatsJni_nativeTpsFormatCode(
        JNIEnv*, jobject, jdouble tps) {
    return static_cast<jlong>(sx_tps_format_code(static_cast<double>(tps)));
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_suixing_agent_data_NativePerfStatsJni_nativeTpsLabelCode(
        JNIEnv*, jobject, jint outputTokens, jlong elapsedMs, jlong firstTokenMs) {
    return static_cast<jlong>(sx_tps_label_code(
        static_cast<std::int32_t>(outputTokens),
        static_cast<std::int64_t>(elapsedMs),
        static_cast<std::int64_t>(firstTokenMs)));
}
