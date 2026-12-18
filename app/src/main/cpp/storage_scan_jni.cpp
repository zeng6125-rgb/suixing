#include <jni.h>

#include <array>
#include <cstddef>
#include <cstdint>
#include <vector>

extern "C" {
int sx_storage_measure_path(
        const std::uint8_t* path_utf8, std::size_t path_len, std::uint64_t* out_stats);
int sx_storage_measure_cleanable(
        const std::uint8_t* path_utf8, std::size_t path_len,
        const std::uint8_t* protected_packed, std::size_t protected_len,
        std::uint8_t can_use_root, std::uint64_t* out_stats);
}

namespace {
constexpr jsize kMaxPathBytes = 4096;
constexpr jsize kMaxProtectedBytes = 256 * 1024;
}  // namespace

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_suixing_agent_data_NativeStorageScanJni_nativeMeasurePath(
        JNIEnv* env, jobject, jbyteArray pathUtf8) {
    if (pathUtf8 == nullptr) return nullptr;
    const jsize pathLen = env->GetArrayLength(pathUtf8);
    if (env->ExceptionCheck() || pathLen <= 0 || pathLen > kMaxPathBytes) return nullptr;
    try {
        std::uint8_t pathBuf[kMaxPathBytes];
        env->GetByteArrayRegion(pathUtf8, 0, pathLen, reinterpret_cast<jbyte*>(pathBuf));
        if (env->ExceptionCheck()) return nullptr;
        std::array<std::uint64_t, 2> stats{};
        const int status = sx_storage_measure_path(
                pathBuf, static_cast<std::size_t>(pathLen), stats.data());
        if (status != 0) return nullptr;
        jlongArray out = env->NewLongArray(2);
        if (out == nullptr || env->ExceptionCheck()) return nullptr;
        jlong values[2] = {
            static_cast<jlong>(stats[0]),
            static_cast<jlong>(stats[1]),
        };
        env->SetLongArrayRegion(out, 0, 2, values);
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(out);
            return nullptr;
        }
        return out;
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_suixing_agent_data_NativeStorageScanJni_nativeMeasureCleanable(
        JNIEnv* env, jobject, jbyteArray pathUtf8, jbyteArray protectedPacked, jboolean canUseRoot) {
    if (pathUtf8 == nullptr) return nullptr;
    const jsize pathLen = env->GetArrayLength(pathUtf8);
    if (env->ExceptionCheck() || pathLen <= 0 || pathLen > kMaxPathBytes) return nullptr;
    const jsize protLen = protectedPacked == nullptr ? 0 : env->GetArrayLength(protectedPacked);
    if (env->ExceptionCheck() || protLen < 0 || protLen > kMaxProtectedBytes) return nullptr;
    try {
        std::uint8_t pathBuf[kMaxPathBytes];
        env->GetByteArrayRegion(pathUtf8, 0, pathLen, reinterpret_cast<jbyte*>(pathBuf));
        if (env->ExceptionCheck()) return nullptr;
        std::uint8_t protStack[4096];
        std::vector<std::uint8_t> protHeap;
        const std::uint8_t* protPtr = nullptr;
        if (protLen > 0) {
            const auto protSize = static_cast<std::size_t>(protLen);
            std::uint8_t* dst = protStack;
            if (protSize > sizeof(protStack)) {
                protHeap.resize(protSize);
                dst = protHeap.data();
            }
            env->GetByteArrayRegion(
                    protectedPacked, 0, protLen, reinterpret_cast<jbyte*>(dst));
            if (env->ExceptionCheck()) return nullptr;
            protPtr = dst;
        }
        std::array<std::uint64_t, 4> stats{};
        const int status = sx_storage_measure_cleanable(
                pathBuf,
                static_cast<std::size_t>(pathLen),
                protPtr,
                static_cast<std::size_t>(protLen),
                canUseRoot == JNI_TRUE ? 1u : 0u,
                stats.data());
        if (status != 0) return nullptr;
        jlongArray out = env->NewLongArray(4);
        if (out == nullptr || env->ExceptionCheck()) return nullptr;
        jlong values[4] = {
            static_cast<jlong>(stats[0]),
            static_cast<jlong>(stats[1]),
            static_cast<jlong>(stats[2]),
            static_cast<jlong>(stats[3]),
        };
        env->SetLongArrayRegion(out, 0, 4, values);
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(out);
            return nullptr;
        }
        return out;
    } catch (...) {
        return nullptr;
    }
}
