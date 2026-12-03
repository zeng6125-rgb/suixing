#include <jni.h>

#include <array>
#include <cstddef>
#include <cstdint>
#include <limits>
#include <vector>

extern "C" {
int sx_tool_is_parallelizable(const std::uint16_t* tool_name, std::size_t tool_len);
int sx_tool_batch_groups(const std::uint16_t* units, std::size_t total_units,
                         const std::uint32_t* lengths, std::size_t count,
                         std::int32_t parallel, std::int32_t* out_sizes,
                         std::size_t out_cap, std::size_t* out_count);
int sx_tool_sanitize_filename(const std::uint16_t* tool, std::size_t tool_len,
                              std::uint16_t* out_units, std::size_t out_cap,
                              std::size_t* out_len);
int sx_tool_spill_prune_plan(const std::int64_t* timestamps, std::size_t len,
                             std::int32_t keep, std::int32_t* out_indices,
                             std::size_t out_cap, std::size_t* out_len);
}

namespace {
void throwJava(JNIEnv* env, const char* type, const char* message) {
    if (env->ExceptionCheck()) return;
    jclass exception = env->FindClass(type);
    if (exception == nullptr) return;
    env->ThrowNew(exception, message);
    env->DeleteLocalRef(exception);
}

struct JStringChars {
    JNIEnv* env;
    jstring str;
    const jchar* chars = nullptr;
    jsize len = 0;

    JStringChars(JNIEnv* env, jstring str) : env(env), str(str) {
        if (str != nullptr) {
            len = env->GetStringLength(str);
            if (len > 0) {
                chars = env->GetStringChars(str, nullptr);
            }
        }
    }

    ~JStringChars() {
        if (chars != nullptr) {
            env->ReleaseStringChars(str, chars);
        }
    }

    JStringChars(const JStringChars&) = delete;
    JStringChars& operator=(const JStringChars&) = delete;
};
}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_agent_NativeToolBatchingJni_nativeIsParallelizable(
        JNIEnv* env, jobject, jstring toolName) {
    if (toolName == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null tool name.");
        return -2;
    }
    JStringChars view(env, toolName);
    if (env->ExceptionCheck() || (view.len > 0 && view.chars == nullptr)) return -2;
    const int status = sx_tool_is_parallelizable(
        reinterpret_cast<const std::uint16_t*>(view.chars),
        static_cast<std::size_t>(view.len));
    if (status == -4) return -1;
    if (status < 0) {
        throwJava(env, "java/io/IOException", "Native tool batching check failed.");
        return -2;
    }
    return static_cast<jint>(status);
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_suixing_agent_agent_NativeToolBatchingJni_nativeBatchGroupSizes(
        JNIEnv* env, jobject, jobjectArray toolNames, jint parallel) {
    if (toolNames == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null tool names array.");
        return nullptr;
    }
    const jsize count_jsize = env->GetArrayLength(toolNames);
    if (env->ExceptionCheck() || count_jsize < 0) return nullptr;
    if (count_jsize == 0) {
        return env->NewIntArray(0);
    }

    const std::size_t count = static_cast<std::size_t>(count_jsize);
    std::vector<std::uint16_t> flat_units;
    std::vector<std::uint32_t> lengths;
    lengths.reserve(count);
    flat_units.reserve(count * 12);

    for (jsize i = 0; i < count_jsize; ++i) {
        jobject elem = env->GetObjectArrayElement(toolNames, i);
        if (env->ExceptionCheck()) return nullptr;
        if (elem == nullptr) {
            throwJava(env, "java/lang/IllegalArgumentException", "Null tool name in batch.");
            return nullptr;
        }
        jstring str = static_cast<jstring>(elem);
        const jsize str_len = env->GetStringLength(str);
        if (env->ExceptionCheck() || str_len < 0) {
            env->DeleteLocalRef(elem);
            return nullptr;
        }
        if (str_len > 0) {
            const std::size_t prev_size = flat_units.size();
            const std::size_t ulen = static_cast<std::size_t>(str_len);
            if (ulen > (std::numeric_limits<std::size_t>::max)() - prev_size) {
                env->DeleteLocalRef(elem);
                return nullptr;
            }
            flat_units.resize(prev_size + ulen);
            env->GetStringRegion(
                str, 0, str_len, reinterpret_cast<jchar*>(flat_units.data() + prev_size));
            if (env->ExceptionCheck()) {
                env->DeleteLocalRef(elem);
                return nullptr;
            }
        }
        env->DeleteLocalRef(elem);
        lengths.push_back(static_cast<std::uint32_t>(str_len));
    }

    std::array<std::int32_t, 64> stack_sizes{};
    std::vector<std::int32_t> heap_sizes;
    std::int32_t* out_ptr = stack_sizes.data();
    if (count > stack_sizes.size()) {
        heap_sizes.resize(count);
        out_ptr = heap_sizes.data();
    }

    std::size_t written = 0;
    const int status = sx_tool_batch_groups(
        flat_units.empty() ? nullptr : flat_units.data(),
        flat_units.size(),
        lengths.data(),
        count,
        static_cast<std::int32_t>(parallel),
        out_ptr,
        count,
        &written);
    if (status == 4) return nullptr;
    if (status != 0) {
        throwJava(env, "java/io/IOException", "Native tool batch grouping failed.");
        return nullptr;
    }

    jintArray result = env->NewIntArray(static_cast<jsize>(written));
    if (result == nullptr || env->ExceptionCheck()) return nullptr;
    if (written > 0) {
        env->SetIntArrayRegion(
            result, 0, static_cast<jsize>(written), reinterpret_cast<const jint*>(out_ptr));
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(result);
            return nullptr;
        }
    }
    return result;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_suixing_agent_agent_NativeToolSpillJni_nativeSanitizeToolFilename(
        JNIEnv* env, jobject, jstring tool) {
    if (tool == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null tool name.");
        return nullptr;
    }
    JStringChars view(env, tool);
    if (env->ExceptionCheck() || (view.len > 0 && view.chars == nullptr)) return nullptr;
    std::array<std::uint16_t, 40> outUnits{};
    std::size_t outLen = 0;
    const int status = sx_tool_sanitize_filename(
        reinterpret_cast<const std::uint16_t*>(view.chars),
        static_cast<std::size_t>(view.len),
        outUnits.data(),
        outUnits.size(),
        &outLen);
    if (status == 4) return nullptr;
    if (status != 0 || outLen > outUnits.size()) {
        throwJava(env, "java/io/IOException", "Native tool filename sanitize failed.");
        return nullptr;
    }
    static_assert(sizeof(jchar) == sizeof(std::uint16_t));
    return env->NewString(reinterpret_cast<const jchar*>(outUnits.data()), static_cast<jsize>(outLen));
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_suixing_agent_agent_NativeToolSpillJni_nativePlanSpillPrune(
        JNIEnv* env, jobject, jlongArray timestamps, jint keep) {
    if (timestamps == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null timestamps array.");
        return nullptr;
    }
    const jsize count_jsize = env->GetArrayLength(timestamps);
    if (env->ExceptionCheck() || count_jsize < 0) return nullptr;
    if (keep <= 0 || count_jsize <= keep) {
        return env->NewIntArray(0);
    }
    try {
        const std::size_t count = static_cast<std::size_t>(count_jsize);
        const std::size_t drop_cap = count - static_cast<std::size_t>(keep);
        std::vector<jlong> ts(count);
        env->GetLongArrayRegion(timestamps, 0, count_jsize, ts.data());
        if (env->ExceptionCheck()) return nullptr;
        std::array<std::int32_t, 64> stack_out{};
        std::vector<std::int32_t> heap_out;
        std::int32_t* out_ptr = stack_out.data();
        if (drop_cap > stack_out.size()) {
            heap_out.resize(drop_cap);
            out_ptr = heap_out.data();
        }
        std::size_t written = 0;
        const int status = sx_tool_spill_prune_plan(
            reinterpret_cast<const std::int64_t*>(ts.data()),
            count,
            static_cast<std::int32_t>(keep),
            out_ptr,
            drop_cap,
            &written);
        if (status == 4) return nullptr;
        if (status != 0 || written > drop_cap) {
            throwJava(env, "java/io/IOException", "Native spill prune planning failed.");
            return nullptr;
        }
        jintArray result = env->NewIntArray(static_cast<jsize>(written));
        if (result == nullptr || env->ExceptionCheck()) return nullptr;
        if (written > 0) {
            env->SetIntArrayRegion(
                result, 0, static_cast<jsize>(written), reinterpret_cast<const jint*>(out_ptr));
            if (env->ExceptionCheck()) {
                env->DeleteLocalRef(result);
                return nullptr;
            }
        }
        return result;
    } catch (const std::bad_alloc&) {
        throwJava(env, "java/lang/OutOfMemoryError", "Unable to allocate native spill prune buffer.");
    } catch (...) {
        throwJava(env, "java/io/IOException", "Native spill prune bridge failed.");
    }
    return nullptr;
}
