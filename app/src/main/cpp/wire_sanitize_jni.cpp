#include <jni.h>

#include <array>
#include <cstddef>
#include <cstdint>
#include <limits>
#include <vector>

extern "C" {
int sx_wire_sanitize(const std::int32_t* kinds, std::size_t msg_count,
                     const std::int32_t* counts, std::size_t batch_count,
                     const std::uint16_t* id_units, std::size_t total_units,
                     const std::uint32_t* id_lens, std::size_t id_count,
                     std::int32_t* out_words, std::size_t out_cap, std::size_t* out_len);
}

namespace {
void throwJava(JNIEnv* env, const char* type, const char* message) {
    if (env->ExceptionCheck()) return;
    jclass exception = env->FindClass(type);
    if (exception == nullptr) return;
    env->ThrowNew(exception, message);
    env->DeleteLocalRef(exception);
}
}  // namespace

extern "C" JNIEXPORT jintArray JNICALL
Java_com_suixing_agent_data_NativeWireSanitizeJni_nativeSanitize(
        JNIEnv* env, jobject, jintArray kindsArray, jintArray countsArray, jobjectArray idsArray) {
    if (kindsArray == nullptr || countsArray == nullptr || idsArray == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null wire sanitize inputs.");
        return nullptr;
    }

    const jsize msg_jsize = env->GetArrayLength(kindsArray);
    const jsize batch_jsize = env->GetArrayLength(countsArray);
    const jsize id_jsize = env->GetArrayLength(idsArray);
    if (env->ExceptionCheck() || msg_jsize < 0 || batch_jsize < 0 || id_jsize < 0) {
        return nullptr;
    }
    if (msg_jsize == 0) {
        jintArray unchanged = env->NewIntArray(1);
        if (unchanged == nullptr || env->ExceptionCheck()) return nullptr;
        const jint flag = -1;
        env->SetIntArrayRegion(unchanged, 0, 1, &flag);
        return unchanged;
    }

    const std::size_t msg_count = static_cast<std::size_t>(msg_jsize);
    const std::size_t batch_count = static_cast<std::size_t>(batch_jsize);
    const std::size_t id_count = static_cast<std::size_t>(id_jsize);

    std::vector<std::int32_t> kinds(msg_count);
    env->GetIntArrayRegion(kindsArray, 0, msg_jsize, reinterpret_cast<jint*>(kinds.data()));
    if (env->ExceptionCheck()) return nullptr;

    std::vector<std::int32_t> counts(batch_count);
    if (batch_count > 0) {
        env->GetIntArrayRegion(countsArray, 0, batch_jsize, reinterpret_cast<jint*>(counts.data()));
        if (env->ExceptionCheck()) return nullptr;
    }

    std::vector<std::uint16_t> flat_units;
    std::vector<std::uint32_t> id_lens;
    id_lens.reserve(id_count);
    flat_units.reserve(id_count * 16);

    for (jsize i = 0; i < id_jsize; ++i) {
        jobject elem = env->GetObjectArrayElement(idsArray, i);
        if (env->ExceptionCheck()) return nullptr;
        if (elem == nullptr) {
            throwJava(env, "java/lang/IllegalArgumentException", "Null wire call id.");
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
        id_lens.push_back(static_cast<std::uint32_t>(str_len));
    }

    const std::size_t out_cap = msg_count + 1;
    std::array<std::int32_t, 129> stack_out{};
    std::vector<std::int32_t> heap_out;
    std::int32_t* out_ptr = stack_out.data();
    if (out_cap > stack_out.size()) {
        heap_out.resize(out_cap);
        out_ptr = heap_out.data();
    }

    std::size_t written = 0;
    const int status = sx_wire_sanitize(
        kinds.data(),
        msg_count,
        counts.empty() ? nullptr : counts.data(),
        batch_count,
        flat_units.empty() ? nullptr : flat_units.data(),
        flat_units.size(),
        id_lens.empty() ? nullptr : id_lens.data(),
        id_count,
        out_ptr,
        out_cap,
        &written);
    if (status == 4) return nullptr;
    if (status != 0) {
        throwJava(env, "java/io/IOException", "Native wire sanitize failed.");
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
