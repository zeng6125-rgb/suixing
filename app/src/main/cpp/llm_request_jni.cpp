#include <jni.h>

#include <cstddef>
#include <cstdint>
#include <limits>
#include <new>
#include <vector>

extern "C" {
using LlmReqConsume = int (*)(void*, const std::uint16_t*, std::size_t);
using LlmReqResolve = int (*)(void*, std::uint32_t, LlmReqConsume, void*);
using LlmReqWrite = bool (*)(void*, const std::uint8_t*, std::size_t);
int sx_llm_request_measure(const std::uint8_t*, std::size_t, std::uint32_t, LlmReqResolve, void*,
                           std::uint64_t*, std::uint64_t*);
int sx_llm_request_write(const std::uint8_t*, std::size_t, std::uint32_t, LlmReqResolve, void*,
                         LlmReqWrite, void*, std::uint64_t, std::uint64_t);
}

namespace {
constexpr jsize kHeaderBytes = 40;
constexpr jsize kMaxDescriptor = 4 * 1024 * 1024;
constexpr jint kMaxStrings = 131072;
constexpr jsize kChunk = 32768;

void fail(JNIEnv* env, const char* message) {
    if (env->ExceptionCheck()) return;
    jclass exception = env->FindClass("java/io/IOException");
    if (exception != nullptr) {
        env->ThrowNew(exception, message);
        env->DeleteLocalRef(exception);
    }
}

void outOfMemory(JNIEnv* env) {
    if (env->ExceptionCheck()) return;
    jclass exception = env->FindClass("java/lang/OutOfMemoryError");
    if (exception != nullptr) {
        env->ThrowNew(exception, "Unable to allocate LLM request descriptor buffer.");
        env->DeleteLocalRef(exception);
    }
}

struct Pool {
    JNIEnv* env;
    jobject strings;
    jmethodID get;
    jint count;
};

struct StringLeaf {
    JNIEnv* env;
    jstring source;
    const jchar* units;
    StringLeaf(JNIEnv* envValue, jstring value) : env(envValue), source(value), units(nullptr) {}
    StringLeaf(const StringLeaf&) = delete;
    StringLeaf& operator=(const StringLeaf&) = delete;
    ~StringLeaf() {
        if (units != nullptr) env->ReleaseStringChars(source, units);
        if (source != nullptr) env->DeleteLocalRef(source);
    }
};

int resolve(void* opaque, std::uint32_t index, LlmReqConsume consume, void* leaf) noexcept {
    auto& pool = *static_cast<Pool*>(opaque);
    if (pool.env->ExceptionCheck()) return -1;
    if (index >= static_cast<std::uint32_t>(pool.count) || consume == nullptr) {
        fail(pool.env, "Invalid native LLM request String reference.");
        return -1;
    }
    // Borrow one jstring and its UTF-16 chars at a time; release before returning.
    StringLeaf value(
        pool.env,
        static_cast<jstring>(pool.env->CallObjectMethod(pool.strings, pool.get, static_cast<jint>(index))));
    if (pool.env->ExceptionCheck()) return -1;
    if (value.source == nullptr) {
        fail(pool.env, "Native LLM request String pool returned null.");
        return -1;
    }
    const auto length = pool.env->GetStringLength(value.source);
    if (pool.env->ExceptionCheck()) return -1;
    if (length == 0) {
        static const std::uint16_t kEmpty = 0;
        return consume(leaf, &kEmpty, 0);
    }
    if (length <= 1024) {
        jchar stack[1024];
        pool.env->GetStringRegion(value.source, 0, length, stack);
        if (pool.env->ExceptionCheck()) return -1;
        return consume(leaf, reinterpret_cast<const std::uint16_t*>(stack), static_cast<std::size_t>(length));
    }
    value.units = pool.env->GetStringChars(value.source, nullptr);
    if (value.units == nullptr || pool.env->ExceptionCheck()) return -1;
    return consume(leaf, reinterpret_cast<const std::uint16_t*>(value.units), static_cast<std::size_t>(length));
}

struct Sink {
    JNIEnv* env;
    jobject target;
    jbyteArray scratch;
    jmethodID write;
};

bool writeChunk(void* opaque, const std::uint8_t* data, std::size_t length) noexcept {
    auto& sink = *static_cast<Sink*>(opaque);
    if (sink.env->ExceptionCheck()) return false;
    if (length > static_cast<std::size_t>(kChunk)) {
        fail(sink.env, "Invalid native LLM request output chunk.");
        return false;
    }
    sink.env->SetByteArrayRegion(sink.scratch, 0, static_cast<jsize>(length),
                                 reinterpret_cast<const jbyte*>(data));
    if (sink.env->ExceptionCheck()) return false;
    sink.env->CallVoidMethod(sink.target, sink.write, sink.scratch, static_cast<jint>(length));
    return !sink.env->ExceptionCheck();
}

bool prepare(JNIEnv* env, jbyteArray descriptor, jobject strings, jint count,
             std::vector<std::uint8_t>& bytes, Pool& pool) {
    if (descriptor == nullptr || strings == nullptr || count < 0 || count > kMaxStrings) {
        fail(env, "Invalid native LLM request descriptor.");
        return false;
    }
    const auto length = env->GetArrayLength(descriptor);
    if (env->ExceptionCheck()) return false;
    if (length < kHeaderBytes || length > kMaxDescriptor) {
        fail(env, "Invalid native LLM request descriptor size.");
        return false;
    }
    jclass type = env->GetObjectClass(strings);
    if (type == nullptr || env->ExceptionCheck()) return false;
    const auto get = env->GetMethodID(type, "get", "(I)Ljava/lang/String;");
    env->DeleteLocalRef(type);
    if (get == nullptr || env->ExceptionCheck()) return false;
    bytes.resize(static_cast<std::size_t>(length));
    env->GetByteArrayRegion(descriptor, 0, length, reinterpret_cast<jbyte*>(bytes.data()));
    if (env->ExceptionCheck()) return false;
    pool = Pool{env, strings, get, count};
    return true;
}
}  // namespace

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_suixing_agent_llm_NativeLlmRequestJni_nativeMeasure(
        JNIEnv* env, jobject, jbyteArray descriptor, jobject strings, jint count) {
    try {
        std::vector<std::uint8_t> bytes;
        Pool pool{};
        if (!prepare(env, descriptor, strings, count, bytes, pool)) return nullptr;
        std::uint64_t byteCount = 0;
        std::uint64_t charCount = 0;
        const auto status = sx_llm_request_measure(
            bytes.data(), bytes.size(), static_cast<std::uint32_t>(count),
            resolve, &pool, &byteCount, &charCount);
        if (env->ExceptionCheck()) return nullptr;
        if (status == 4) return nullptr;  // Compatibility fallback before upload begins.
        const auto maxLong = static_cast<std::uint64_t>(std::numeric_limits<jlong>::max());
        if (status != 0 || byteCount > maxLong || charCount > maxLong) {
            fail(env, "Native LLM request measurement failed.");
            return nullptr;
        }
        jlongArray result = env->NewLongArray(2);
        if (result == nullptr || env->ExceptionCheck()) return nullptr;
        const jlong values[2] = {static_cast<jlong>(byteCount), static_cast<jlong>(charCount)};
        env->SetLongArrayRegion(result, 0, 2, values);
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(result);
            return nullptr;
        }
        return result;
    } catch (const std::bad_alloc&) {
        outOfMemory(env);
    } catch (...) {
        fail(env, "Native LLM request measure bridge failed.");
    }
    return nullptr;
}

extern "C" JNIEXPORT void JNICALL
Java_com_suixing_agent_llm_NativeLlmRequestJni_nativeWrite(
        JNIEnv* env, jobject, jbyteArray descriptor, jobject strings, jint count,
        jlong byteCount, jlong charCount, jobject target, jbyteArray scratch) {
    try {
        if (byteCount < 0 || charCount < 0 || target == nullptr || scratch == nullptr ||
            env->GetArrayLength(scratch) < kChunk) {
            fail(env, "Invalid native LLM request output sink.");
            return;
        }
        std::vector<std::uint8_t> bytes;
        Pool pool{};
        if (!prepare(env, descriptor, strings, count, bytes, pool)) return;
        jclass type = env->GetObjectClass(target);
        if (type == nullptr || env->ExceptionCheck()) return;
        const auto method = env->GetMethodID(type, "writeBytes", "([BI)V");
        env->DeleteLocalRef(type);
        if (method == nullptr || env->ExceptionCheck()) return;
        Sink sink{env, target, scratch, method};
        const auto status = sx_llm_request_write(
            bytes.data(), bytes.size(), static_cast<std::uint32_t>(count),
            resolve, &pool, writeChunk, &sink,
            static_cast<std::uint64_t>(byteCount), static_cast<std::uint64_t>(charCount));
        if (env->ExceptionCheck()) return;
        if (status != 0) fail(env, "Native LLM request write failed.");
    } catch (const std::bad_alloc&) {
        outOfMemory(env);
    } catch (...) {
        fail(env, "Native LLM request write bridge failed.");
    }
}
