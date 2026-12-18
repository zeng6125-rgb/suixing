#include <jni.h>
#include <cstddef>
#include <cstdint>
#include <vector>

extern "C" {
struct SearchBuffer { std::uint8_t* data; std::size_t len; };
void sx_search_free(std::uint8_t*, std::size_t);
int sx_transcript_plan(const std::uint8_t*, std::size_t, SearchBuffer*);
using LogConsume = int (*)(void*, const std::uint8_t*, std::size_t);
using LogCheckpoint = int (*)(void*);
int sx_chat_log_read(int, std::uint64_t, std::uint64_t, LogConsume, void*, LogCheckpoint, void*);
std::int64_t sx_chat_log_window_start(int, std::int64_t, int, LogCheckpoint, void*);
int sx_chat_log_cut(const std::uint8_t*, std::size_t, std::size_t, bool);
int sx_chat_log_locate(int, std::uint64_t, std::uint64_t, const std::uint8_t*, std::size_t, std::int64_t*);
int sx_chat_log_locate_pair(int, std::uint64_t, const std::uint8_t*, std::size_t, const std::uint8_t*, std::size_t, std::int64_t*);
using StringConsumer = int (*)(void*, const std::uint16_t*, std::size_t, bool);
using VisitString = int (*)(void*, std::size_t, StringConsumer, void*);
int sx_stored_msg_encode_jsonl(
    const std::int32_t*, std::size_t, const std::int64_t*, std::size_t, std::size_t,
    VisitString, void*, SearchBuffer*);
int sx_markdown_runtime(std::uint32_t, const std::uint16_t*, std::size_t, std::size_t, bool, SearchBuffer*);
}
namespace {
void failure(JNIEnv* env, const char* message) {
    if (env->ExceptionCheck()) return;
    jclass type = env->FindClass("java/io/IOException");
    if (type) { env->ThrowNew(type, message); env->DeleteLocalRef(type); }
}
jbyteArray resultBytes(JNIEnv* env, SearchBuffer& value) {
    jbyteArray result = env->NewByteArray(static_cast<jsize>(value.len));
    if (result) env->SetByteArrayRegion(result, 0, static_cast<jsize>(value.len), reinterpret_cast<const jbyte*>(value.data));
    sx_search_free(value.data, value.len);
    return result;
}
int descriptor(JNIEnv* env, jobject file) {
    jclass type = env->GetObjectClass(file);
    const auto field = env->GetFieldID(type, "descriptor", "I");
    env->DeleteLocalRef(type);
    return field ? env->GetIntField(file, field) : -1;
}
struct LogSink { JNIEnv* env; jobject sink; jmethodID accept; };
struct ReadCheckpoint { JNIEnv* env; jobject target; jmethodID method; };
ReadCheckpoint readCheckpoint(JNIEnv* env, jobject target) {
    if (!target) return {env, nullptr, nullptr};
    auto type = env->GetObjectClass(target);
    const auto method = env->GetMethodID(type, "check", "()V");
    env->DeleteLocalRef(type);
    return {env, target, method};
}
int checkLog(void* context) noexcept {
    auto& checkpoint = *static_cast<ReadCheckpoint*>(context);
    checkpoint.env->CallVoidMethod(checkpoint.target, checkpoint.method);
    return checkpoint.env->ExceptionCheck() ? -1 : 0;
}
int acceptLog(void* context, const std::uint8_t* data, std::size_t length) noexcept {
    auto& sink = *static_cast<LogSink*>(context);
    // Rust owns these bytes until the synchronous sink returns.
    auto buffer = sink.env->NewDirectByteBuffer(const_cast<std::uint8_t*>(data), static_cast<jlong>(length));
    if (!buffer) return -1;
    sink.env->CallVoidMethod(sink.sink, sink.accept, buffer);
    sink.env->DeleteLocalRef(buffer);
    return sink.env->ExceptionCheck() ? -1 : 0;
}
template <typename T, std::size_t StackCapacity>
struct SmallBuffer {
    T stack[StackCapacity];
    std::vector<T> heap;
    T* dataPtr = stack;
    std::size_t count = 0;

    T* prepare(std::size_t size) {
        count = size;
        if (size <= StackCapacity) {
            dataPtr = stack;
        } else {
            heap.resize(size);
            dataPtr = heap.data();
        }
        return dataPtr;
    }
    const T* data() const noexcept { return dataPtr; }
    std::size_t size() const noexcept { return count; }
};
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_ui_chat_NativeTranscriptJni_nativePlan(JNIEnv* env, jobject, jintArray request) {
    const auto length = env->GetArrayLength(request);
    SmallBuffer<jint, 256> values;
    auto* ptr = values.prepare(static_cast<std::size_t>(length));
    if (length > 0) env->GetIntArrayRegion(request, 0, length, ptr);
    if (env->ExceptionCheck()) return nullptr;
    SearchBuffer output{};
    if (sx_transcript_plan(reinterpret_cast<const std::uint8_t*>(values.data()), values.size() * sizeof(jint), &output) != 0) { failure(env, "Native transcript grouping failed."); return nullptr; }
    return resultBytes(env, output);
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_suixing_agent_data_NativeChatLogJni_nativeRead(JNIEnv* env, jobject, jobject file, jlong start, jlong end, jobject target, jobject check) {
    const auto fd = descriptor(env, file); if (env->ExceptionCheck()) return false;
    auto type = env->GetObjectClass(target); const auto accept = env->GetMethodID(type, "accept", "(Ljava/nio/ByteBuffer;)V"); env->DeleteLocalRef(type);
    if (env->ExceptionCheck()) return false;
    auto checkpoint = readCheckpoint(env, check);
    if (env->ExceptionCheck()) return false;
    LogSink sink{env, target, accept};
    const auto status = sx_chat_log_read(fd, start, end, acceptLog, &sink,
        checkpoint.method ? checkLog : nullptr, &checkpoint);
    if (status == 4) return false;
    if (status != 0) { failure(env, "Native committed transcript read failed."); return false; }
    return true;
}
extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeChatLogJni_nativeCut(JNIEnv* env, jobject, jbyteArray request, jint want, jboolean atStart) {
    const auto length = env->GetArrayLength(request);
    SmallBuffer<std::uint8_t, 1024> bytes;
    auto* ptr = bytes.prepare(static_cast<std::size_t>(length));
    if (length > 0) env->GetByteArrayRegion(request, 0, length, reinterpret_cast<jbyte*>(ptr));
    if (env->ExceptionCheck()) return -1;
    return sx_chat_log_cut(bytes.data(), bytes.size(), want, atStart);
}
extern "C" JNIEXPORT jlong JNICALL
Java_com_suixing_agent_data_NativeChatLogJni_nativeWindowStart(JNIEnv* env, jobject, jobject file, jlong end, jint turns, jobject check) {
    const auto fd = descriptor(env, file);
    if (env->ExceptionCheck()) return -1;
    auto checkpoint = readCheckpoint(env, check);
    if (env->ExceptionCheck()) return -1;
    return sx_chat_log_window_start(fd, end, turns, checkpoint.method ? checkLog : nullptr, &checkpoint);
}
extern "C" JNIEXPORT jlong JNICALL
Java_com_suixing_agent_data_NativeChatLogJni_nativeLocate(JNIEnv* env, jobject, jobject file, jlong start, jlong end, jbyteArray request) {
    const auto fd = descriptor(env, file); if (env->ExceptionCheck()) return -1;
    const auto length = env->GetArrayLength(request);
    SmallBuffer<std::uint8_t, 1024> bytes;
    auto* ptr = bytes.prepare(static_cast<std::size_t>(length));
    if (length > 0) env->GetByteArrayRegion(request, 0, length, reinterpret_cast<jbyte*>(ptr));
    if (env->ExceptionCheck()) return -1;
    std::int64_t output = -1;
    if (sx_chat_log_locate(fd, start, end, bytes.data(), bytes.size(), &output) != 0) failure(env, "Native transcript offset scan failed.");
    return output;
}
extern "C" JNIEXPORT jlongArray JNICALL
Java_com_suixing_agent_data_NativeChatLogJni_nativeLocatePair(JNIEnv* env, jobject, jobject file, jlong end, jbyteArray first, jbyteArray last) {
    const auto fd = descriptor(env, file);
    if (env->ExceptionCheck()) return nullptr;
    const auto firstLength = env->GetArrayLength(first);
    const auto lastLength = env->GetArrayLength(last);
    SmallBuffer<std::uint8_t, 256> firstBytes;
    SmallBuffer<std::uint8_t, 256> lastBytes;
    auto* firstPtr = firstBytes.prepare(static_cast<std::size_t>(firstLength));
    auto* lastPtr = lastBytes.prepare(static_cast<std::size_t>(lastLength));
    if (firstLength > 0) env->GetByteArrayRegion(first, 0, firstLength, reinterpret_cast<jbyte*>(firstPtr));
    if (env->ExceptionCheck()) return nullptr;
    if (lastLength > 0) env->GetByteArrayRegion(last, 0, lastLength, reinterpret_cast<jbyte*>(lastPtr));
    if (env->ExceptionCheck()) return nullptr;
    std::int64_t offsets[2];
    if (sx_chat_log_locate_pair(fd, end, firstBytes.data(), firstBytes.size(), lastBytes.data(), lastBytes.size(), offsets) != 0) {
        failure(env, "Native transcript checkpoint scan failed.");
        return nullptr;
    }
    const jlong values[2] = {offsets[0], offsets[1]};
    const auto result = env->NewLongArray(2);
    if (result) env->SetLongArrayRegion(result, 0, 2, values);
    return result;
}
struct StringArrayVisitor {
    JNIEnv* env;
    jobjectArray strings;
    jsize count;
};
int visitStoredMessageString(
    void* context, std::size_t index, StringConsumer consumer, void* consumerCtx
) noexcept {
    auto& state = *static_cast<StringArrayVisitor*>(context);
    if (index >= static_cast<std::size_t>(state.count)) return 2;
    jobject element = state.env->GetObjectArrayElement(state.strings, static_cast<jsize>(index));
    if (state.env->ExceptionCheck()) return 2;
    if (element == nullptr) {
        return consumer(consumerCtx, nullptr, 0, true);
    }
    auto str = static_cast<jstring>(element);
    const auto len = state.env->GetStringLength(str);
    if (state.env->ExceptionCheck()) {
        state.env->DeleteLocalRef(element);
        return 2;
    }
    int status = 0;
    if (len == 0) {
        status = consumer(consumerCtx, nullptr, 0, false);
    } else if (len <= 1024) {
        jchar stackUnits[1024];
        state.env->GetStringRegion(str, 0, len, stackUnits);
        if (state.env->ExceptionCheck()) {
            state.env->DeleteLocalRef(element);
            return 2;
        }
        status = consumer(
            consumerCtx,
            reinterpret_cast<const std::uint16_t*>(stackUnits),
            static_cast<std::size_t>(len),
            false);
    } else {
        const jchar* chars = state.env->GetStringChars(str, nullptr);
        if (!chars || state.env->ExceptionCheck()) {
            if (chars) state.env->ReleaseStringChars(str, chars);
            state.env->DeleteLocalRef(element);
            return 2;
        }
        status = consumer(
            consumerCtx,
            reinterpret_cast<const std::uint16_t*>(chars),
            static_cast<std::size_t>(len),
            false);
        state.env->ReleaseStringChars(str, chars);
    }
    state.env->DeleteLocalRef(element);
    return status;
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_data_NativeChatLogJni_nativeEncodeJsonl(
    JNIEnv* env, jobject, jobjectArray strings, jintArray ints, jlongArray longs
) {
    if (!strings || !ints || !longs) return nullptr;
    const auto strCount = env->GetArrayLength(strings);
    const auto intLen = env->GetArrayLength(ints);
    const auto longLen = env->GetArrayLength(longs);
    if (env->ExceptionCheck() || strCount < 0 || intLen <= 0 || longLen < 0) return nullptr;
    SmallBuffer<jint, 256> intBuf;
    SmallBuffer<jlong, 128> longBuf;
    auto* intPtr = intBuf.prepare(static_cast<std::size_t>(intLen));
    env->GetIntArrayRegion(ints, 0, intLen, intPtr);
    if (env->ExceptionCheck()) return nullptr;
    auto* longPtr = longBuf.prepare(static_cast<std::size_t>(longLen));
    if (longLen > 0) env->GetLongArrayRegion(longs, 0, longLen, longPtr);
    if (env->ExceptionCheck()) return nullptr;
    StringArrayVisitor visitor{env, strings, strCount};
    SearchBuffer output{};
    const auto status = sx_stored_msg_encode_jsonl(
        reinterpret_cast<const std::int32_t*>(intBuf.data()), intBuf.size(),
        reinterpret_cast<const std::int64_t*>(longBuf.data()), longBuf.size(),
        static_cast<std::size_t>(strCount),
        visitStoredMessageString, &visitor, &output);
    if (status != 0) return nullptr;
    return resultBytes(env, output);
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_ui_chat_markdown_NativeMarkdownJni_nativeRuntime(JNIEnv* env, jobject, jint op, jstring source, jint from, jint parameter, jboolean flag) {
    const auto length = env->GetStringLength(source);
    if (from < 0 || from > length) { failure(env, "Invalid native Markdown source range."); return nullptr; }
    const auto sliceLen = length - from;
    const jchar* pinned = nullptr;
    const jchar* ptr = nullptr;
    SmallBuffer<jchar, 2048> units;
    if (sliceLen > 0) {
        if (static_cast<std::size_t>(sliceLen) <= 2048 || from > sliceLen) {
            auto* dst = units.prepare(static_cast<std::size_t>(sliceLen));
            env->GetStringRegion(source, from, sliceLen, dst);
            if (env->ExceptionCheck()) return nullptr;
            ptr = units.data();
        } else {
            pinned = env->GetStringChars(source, nullptr);
            if (!pinned || env->ExceptionCheck()) {
                if (pinned) env->ReleaseStringChars(source, pinned);
                return nullptr;
            }
            ptr = pinned + from;
        }
    }
    SearchBuffer output{};
    const auto status = sx_markdown_runtime(
        op, reinterpret_cast<const std::uint16_t*>(ptr), static_cast<std::size_t>(sliceLen),
        parameter, flag, &output);
    if (pinned) env->ReleaseStringChars(source, pinned);
    if (status == 4) return nullptr;
    if (status != 0) { failure(env, "Native streaming Markdown computation failed."); return nullptr; }
    return resultBytes(env, output);
}
