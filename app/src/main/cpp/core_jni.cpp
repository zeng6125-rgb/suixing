#include <jni.h>
#include <cstdint>
#include <cstddef>
#include <vector>
extern "C" {
struct SearchBuffer { std::uint8_t* data; std::size_t len; };
std::uint64_t sx_search_create();
void sx_search_release(std::uint64_t);
void sx_search_cancel(std::uint64_t);
void sx_search_free(std::uint8_t*, std::size_t);
int sx_core_tokens(const std::uint16_t*, std::size_t, int*);
bool sx_core_retry(int, bool, int, int, bool, bool, bool);
int sx_drawer_drag_axis(float, float, float);
struct VelocitySample;
float sx_drawer_velocity(const VelocitySample*, std::size_t, std::size_t, float);
bool sx_drawer_settle_open(bool, float);
int sx_core_json(std::uint64_t, const std::uint16_t*, std::size_t, SearchBuffer*);
int sx_core_json_sync(const std::uint16_t*, std::size_t, SearchBuffer*);
int sx_core_trim_chunk(const std::int32_t*, const std::uint8_t*, std::size_t, int, int, int, std::int32_t*);
int sx_json_measure(const std::uint16_t*, std::size_t, std::uint64_t*, std::uint64_t*);
int sx_json_write(const std::uint16_t*, std::size_t, bool, bool (*)(void*, const std::uint8_t*, std::size_t), void*);
int sx_core_sha256(const std::uint8_t*, std::size_t, std::uint8_t*);
}
namespace {
void fail(JNIEnv* env, const char* type, const char* message) {
    if (env->ExceptionCheck()) return;
    auto cls = env->FindClass(type);
    if (cls) { env->ThrowNew(cls, message); env->DeleteLocalRef(cls); }
}
struct Text {
    JNIEnv* env; jstring source; const jchar* chars;
    Text(JNIEnv* e, jstring s) : env(e), source(s), chars(s ? e->GetStringChars(s, nullptr) : nullptr) {}
    ~Text() { if (chars) env->ReleaseStringChars(source, chars); }
};
template <std::size_t StackUnits>
struct HybridText {
    JNIEnv* env;
    jstring source;
    jchar stack[StackUnits];
    const jchar* pinned = nullptr;
    const jchar* ptr = nullptr;
    jsize len = 0;

    HybridText(JNIEnv* e, jstring s) : env(e), source(s) {
        if (!s) return;
        len = e->GetStringLength(s);
        if (e->ExceptionCheck() || len <= 0) {
            len = 0;
            return;
        }
        if (static_cast<std::size_t>(len) <= StackUnits) {
            e->GetStringRegion(s, 0, len, stack);
            if (!e->ExceptionCheck()) ptr = stack;
        } else {
            pinned = e->GetStringChars(s, nullptr);
            if (!e->ExceptionCheck()) ptr = pinned;
        }
    }
    ~HybridText() {
        if (pinned) env->ReleaseStringChars(source, pinned);
    }
    HybridText(const HybridText&) = delete;
    HybridText& operator=(const HybridText&) = delete;
};
struct Response { SearchBuffer value{nullptr, 0}; ~Response() { if (value.data) sx_search_free(value.data, value.len); } };
bool succeeded(JNIEnv* env, int status) {
    if (status == 0) return true;
    fail(env, status == 1 ? "java/util/concurrent/CancellationException" : "java/io/IOException", "Native core operation failed.");
    return false;
}
struct Sink { JNIEnv* env; jobject target; jbyteArray scratch; jmethodID method; };
bool writeChunk(void* opaque, const std::uint8_t* data, std::size_t length) {
    auto& sink = *static_cast<Sink*>(opaque);
    if (sink.env->ExceptionCheck() || length > 32768) return false;
    sink.env->SetByteArrayRegion(sink.scratch, 0, static_cast<jsize>(length), reinterpret_cast<const jbyte*>(data));
    if (sink.env->ExceptionCheck()) return false;
    sink.env->CallVoidMethod(sink.target, sink.method, sink.scratch, static_cast<jint>(length));
    return !sink.env->ExceptionCheck();
}
}
extern "C" JNIEXPORT jlong JNICALL Java_com_suixing_agent_core_NativeCoreJni_nativeCreate(JNIEnv* env, jobject) {
    const auto id = sx_search_create();
    if (!id || id > INT64_MAX) { if (id) sx_search_release(id); fail(env, "java/io/IOException", "Cannot create native core task."); return 0; }
    return static_cast<jlong>(id);
}
extern "C" JNIEXPORT void JNICALL Java_com_suixing_agent_core_NativeCoreJni_nativeCancel(JNIEnv*, jobject, jlong id) { if (id > 0) sx_search_cancel(id); }
extern "C" JNIEXPORT void JNICALL Java_com_suixing_agent_core_NativeCoreJni_nativeRelease(JNIEnv*, jobject, jlong id) { if (id > 0) sx_search_release(id); }
extern "C" JNIEXPORT jint JNICALL Java_com_suixing_agent_core_NativeCoreJni_nativeDrawerAxis(JNIEnv*, jobject, jfloat x, jfloat y, jfloat slop) {
    return sx_drawer_drag_axis(x, y, slop);
}
extern "C" JNIEXPORT jfloat JNICALL Java_com_suixing_agent_core_NativeCoreJni_nativeDrawerVelocity(JNIEnv* env, jobject, jobject buffer, jint next, jint count, jfloat maxVelocity) {
    auto* samples = static_cast<VelocitySample*>(env->GetDirectBufferAddress(buffer));
    if (!samples || env->GetDirectBufferCapacity(buffer) != 20 * 16 ||
        next < 0 || next >= 20 || count < 0 || count > 20) {
        fail(env, "java/lang/IllegalArgumentException", "Invalid drawer velocity history.");
        return 0;
    }
    return sx_drawer_velocity(samples, next, count, maxVelocity);
}
extern "C" JNIEXPORT jboolean JNICALL Java_com_suixing_agent_core_NativeCoreJni_nativeDrawerReleaseOpen(JNIEnv*, jobject, jboolean openByDistance, jfloat velocityDpPerSecond) {
    return sx_drawer_settle_open(openByDistance == JNI_TRUE, velocityDpPerSecond) ? JNI_TRUE : JNI_FALSE;
}
extern "C" JNIEXPORT jint JNICALL Java_com_suixing_agent_core_NativeCoreJni_nativeTokens(JNIEnv* env, jobject, jstring source) {
    if (!source) { fail(env, "java/lang/IllegalArgumentException", "Null token text."); return 0; }
    HybridText<2048> text(env, source);
    if (env->ExceptionCheck() || (text.len > 0 && !text.ptr)) return 0;
    int result = 0;
    const int status = sx_core_tokens(reinterpret_cast<const std::uint16_t*>(text.ptr), static_cast<std::size_t>(text.len), &result);
    return succeeded(env, status) ? result : 0;
}
extern "C" JNIEXPORT jboolean JNICALL Java_com_suixing_agent_core_NativeCoreJni_nativeRetry(JNIEnv*, jobject, jint status, jboolean present, jint attempt, jint max, jboolean received, jboolean cancelled, jboolean mid) {
    return sx_core_retry(status, present == JNI_TRUE, attempt, max, received == JNI_TRUE, cancelled == JNI_TRUE, mid == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}
extern "C" JNIEXPORT jintArray JNICALL Java_com_suixing_agent_core_NativeCoreJni_nativeTrimChunk(JNIEnv* env, jobject, jintArray costs, jbyteArray users, jint count, jint budget, jint used, jint kept) {
    if (!costs || !users || budget <= 0 || kept < 0) { fail(env, "java/lang/IllegalArgumentException", "Invalid history budget batch."); return nullptr; }
    constexpr jsize maxBatch = 64;
    if (count < 1 || count > maxBatch || count > env->GetArrayLength(costs) ||
        count > env->GetArrayLength(users)) { fail(env, "java/lang/IllegalArgumentException", "Invalid history budget batch size."); return nullptr; }
    jint costData[maxBatch];
    jbyte roleData[maxBatch];
    env->GetIntArrayRegion(costs, 0, count, costData);
    if (env->ExceptionCheck()) return nullptr;
    env->GetByteArrayRegion(users, 0, count, roleData);
    if (env->ExceptionCheck()) return nullptr;
    std::int32_t values[4] = {};
    const int status = sx_core_trim_chunk(reinterpret_cast<const std::int32_t*>(costData), reinterpret_cast<const std::uint8_t*>(roleData), count, budget, used, kept, values);
    if (!succeeded(env, status)) return nullptr;
    auto result = env->NewIntArray(4);
    if (result) env->SetIntArrayRegion(result, 0, 4, values);
    return env->ExceptionCheck() ? nullptr : result;
}
extern "C" JNIEXPORT jlongArray JNICALL Java_com_suixing_agent_core_NativeCoreJni_nativeMeasureString(JNIEnv* env, jobject, jstring source) {
    if (!source) { fail(env, "java/lang/IllegalArgumentException", "Null JSON string."); return nullptr; }
    Text text(env, source);
    if (!text.chars) return nullptr;
    std::uint64_t bytes = 0, chars = 0;
    const int status = sx_json_measure(reinterpret_cast<const std::uint16_t*>(text.chars), env->GetStringLength(source), &bytes, &chars);
    if (!succeeded(env, status)) return nullptr;
    auto result = env->NewLongArray(2);
    if (result) { const jlong values[2] = {static_cast<jlong>(bytes), static_cast<jlong>(chars)}; env->SetLongArrayRegion(result, 0, 2, values); }
    return env->ExceptionCheck() ? nullptr : result;
}
extern "C" JNIEXPORT void JNICALL Java_com_suixing_agent_core_NativeCoreJni_nativeWriteString(JNIEnv* env, jobject, jstring source, jobject target, jbyteArray scratch, jboolean quoted) {
    if (!source || !target || !scratch || env->GetArrayLength(scratch) < 32768) { fail(env, "java/lang/IllegalArgumentException", "Invalid JSON sink."); return; }
    Text text(env, source);
    if (!text.chars) return;
    auto cls = env->GetObjectClass(target);
    if (!cls) return;
    auto method = env->GetMethodID(cls, "writeBytes", "([BI)V");
    env->DeleteLocalRef(cls);
    if (!method) return;
    Sink sink{env, target, scratch, method};
    const int status = sx_json_write(reinterpret_cast<const std::uint16_t*>(text.chars), env->GetStringLength(source), quoted == JNI_TRUE, writeChunk, &sink);
    succeeded(env, status);
}
extern "C" JNIEXPORT jbyteArray JNICALL Java_com_suixing_agent_core_NativeCoreJni_nativeParseValue(JNIEnv* env, jobject, jlong id, jstring source) {
    if (id <= 0 || !source) { fail(env, "java/io/IOException", "Invalid native core JSON request."); return nullptr; }
    HybridText<2048> text(env, source);
    if (env->ExceptionCheck() || (text.len > 0 && !text.ptr)) return nullptr;
    Response response;
    const int status = sx_core_json(id, reinterpret_cast<const std::uint16_t*>(text.ptr), static_cast<std::size_t>(text.len), &response.value);
    if (status == 4) return nullptr;
    if (!succeeded(env, status)) return nullptr;
    if (!response.value.data || response.value.len < 20 || response.value.len > 8 * 1024 * 1024 + 20) { fail(env, "java/io/IOException", "Invalid native core JSON response."); return nullptr; }
    auto bytes = env->NewByteArray(static_cast<jsize>(response.value.len));
    if (bytes) env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(response.value.len), reinterpret_cast<const jbyte*>(response.value.data));
    return env->ExceptionCheck() ? nullptr : bytes;
}
extern "C" JNIEXPORT jbyteArray JNICALL Java_com_suixing_agent_core_NativeCoreJni_nativeParseValueSync(JNIEnv* env, jobject, jstring source) {
    if (!source) { fail(env, "java/io/IOException", "Invalid native core JSON request."); return nullptr; }
    HybridText<2048> text(env, source);
    if (env->ExceptionCheck() || (text.len > 0 && !text.ptr)) return nullptr;
    Response response;
    const int status = sx_core_json_sync(reinterpret_cast<const std::uint16_t*>(text.ptr), static_cast<std::size_t>(text.len), &response.value);
    if (status == 4) return nullptr;
    if (!succeeded(env, status)) return nullptr;
    if (!response.value.data || response.value.len < 20 || response.value.len > 8 * 1024 * 1024 + 20) { fail(env, "java/io/IOException", "Invalid native core JSON response."); return nullptr; }
    auto bytes = env->NewByteArray(static_cast<jsize>(response.value.len));
    if (bytes) env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(response.value.len), reinterpret_cast<const jbyte*>(response.value.data));
    return env->ExceptionCheck() ? nullptr : bytes;
}
extern "C" JNIEXPORT jbyteArray JNICALL Java_com_suixing_agent_core_NativeCoreJni_nativeSha256(JNIEnv* env, jobject, jbyteArray source) {
    if (!source) { fail(env, "java/lang/IllegalArgumentException", "Null SHA-256 input."); return nullptr; }
    const jsize length = env->GetArrayLength(source);
    if (env->ExceptionCheck() || length < 0) return nullptr;
    std::uint8_t digest[32] = {};
    std::uint8_t stack[4096];
    std::vector<std::uint8_t> heap;
    std::uint8_t* ptr = stack;
    if (length > static_cast<jsize>(sizeof(stack))) {
        heap.resize(static_cast<std::size_t>(length));
        ptr = heap.data();
    }
    if (length > 0) {
        env->GetByteArrayRegion(source, 0, length, reinterpret_cast<jbyte*>(ptr));
        if (env->ExceptionCheck()) return nullptr;
    }
    if (!succeeded(env, sx_core_sha256(ptr, static_cast<std::size_t>(length), digest))) return nullptr;
    auto result = env->NewByteArray(32);
    if (result) env->SetByteArrayRegion(result, 0, 32, reinterpret_cast<const jbyte*>(digest));
    return env->ExceptionCheck() ? nullptr : result;
}
