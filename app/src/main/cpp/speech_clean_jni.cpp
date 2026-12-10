#include <jni.h>

#include <cstddef>
#include <cstdint>
#include <exception>
#include <new>

extern "C" {
struct Utf16Buffer {
    std::uint16_t* data;
    std::size_t len;
};
int sx_speech_clean_u16(const std::uint16_t* input, std::size_t len, Utf16Buffer* output);
void sx_utf16_free(std::uint16_t* data, std::size_t len);
}

namespace {
constexpr jsize kMaxInputUnits = 4 * 1024 * 1024;
constexpr std::size_t kMaxOutputUnits = 4 * 1024 * 1024;
static_assert(sizeof(jchar) == sizeof(std::uint16_t));

void throwJava(JNIEnv* env, const char* type, const char* message) {
    if (env->ExceptionCheck()) return;
    jclass exception = env->FindClass(type);
    if (exception == nullptr) return;
    env->ThrowNew(exception, message);
    env->DeleteLocalRef(exception);
}

struct RustUtf16Response {
    Utf16Buffer value{nullptr, 0};
    RustUtf16Response() = default;
    RustUtf16Response(const RustUtf16Response&) = delete;
    RustUtf16Response& operator=(const RustUtf16Response&) = delete;
    ~RustUtf16Response() {
        if (value.data != nullptr) sx_utf16_free(value.data, value.len);
    }
};

template <std::size_t StackCapacity>
struct HybridUtf16Input {
    JNIEnv* env;
    jstring source;
    jchar stack[StackCapacity];
    const jchar* pinned = nullptr;
    const jchar* dataPtr = nullptr;
    std::size_t count = 0;

    HybridUtf16Input(JNIEnv* e, jstring s, jsize length) : env(e), source(s), count(static_cast<std::size_t>(length)) {
        if (length <= 0) {
            count = 0;
            return;
        }
        if (count <= StackCapacity) {
            e->GetStringRegion(s, 0, length, stack);
            if (!e->ExceptionCheck()) dataPtr = stack;
        } else {
            pinned = e->GetStringChars(s, nullptr);
            if (!e->ExceptionCheck()) dataPtr = pinned;
        }
    }
    ~HybridUtf16Input() {
        if (pinned != nullptr) env->ReleaseStringChars(source, pinned);
    }
    HybridUtf16Input(const HybridUtf16Input&) = delete;
    HybridUtf16Input& operator=(const HybridUtf16Input&) = delete;
};
}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_suixing_agent_voice_NativeSpeechCleanJni_nativeClean(
        JNIEnv* env, jobject, jstring text) {
    if (text == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null speech text.");
        return nullptr;
    }
    const jsize length = env->GetStringLength(text);
    if (env->ExceptionCheck() || length < 0 || length > kMaxInputUnits) return nullptr;
    try {
        HybridUtf16Input<2048> units(env, text, length);
        if (env->ExceptionCheck() || (units.count > 0 && units.dataPtr == nullptr)) return nullptr;
        RustUtf16Response response;
        const int status = sx_speech_clean_u16(
            reinterpret_cast<const std::uint16_t*>(units.dataPtr), units.count, &response.value);
        if (status == 4) return nullptr;
        if (status != 0) {
            throwJava(env, "java/io/IOException", status == 3 ? "Native speech cleaner panicked." : "Native speech clean failed.");
            return nullptr;
        }
        if (response.value.len > kMaxOutputUnits ||
            (response.value.len > 0 && response.value.data == nullptr)) {
            throwJava(env, "java/io/IOException", "Invalid native speech clean buffer.");
            return nullptr;
        }
        if (response.value.len == 0) {
            static const jchar kEmpty = 0;
            return env->NewString(&kEmpty, 0);
        }
        return env->NewString(
            reinterpret_cast<const jchar*>(response.value.data),
            static_cast<jsize>(response.value.len));
    } catch (const std::bad_alloc&) {
        throwJava(env, "java/lang/OutOfMemoryError", "Unable to allocate speech clean buffer.");
    } catch (const std::exception&) {
        throwJava(env, "java/io/IOException", "Native speech clean bridge failed.");
    } catch (...) {
        throwJava(env, "java/io/IOException", "Native speech clean failed.");
    }
    return nullptr;
}
