#include <jni.h>

#include <array>
#include <cstddef>
#include <cstdint>
#include <exception>

extern "C" {
int sx_shell_drives_ui(const std::uint16_t* cmd, std::size_t len);
int sx_shell_inspect_input_fx(
        const std::uint16_t* cmd, std::size_t len, std::uint32_t* out_words);
int sx_shell_pre_inspect(
        const std::uint16_t* cmd, std::size_t len, std::uint32_t* out_words);
int sx_shell_parse_setting_write(
        const std::uint16_t* cmd, std::size_t len, std::uint32_t* out_fields);
}

namespace {

constexpr jsize kMaxCommandUnits = 1024 * 1024;
constexpr int kCompatStatus = 4;

class Utf16Command {
public:
    Utf16Command(JNIEnv* env, jstring value, jsize len) : env_(env), value_(value) {
        if (len > 0) units_ = env_->GetStringChars(value_, nullptr);
    }
    Utf16Command(const Utf16Command&) = delete;
    Utf16Command& operator=(const Utf16Command&) = delete;
    ~Utf16Command() {
        if (units_ != nullptr) env_->ReleaseStringChars(value_, units_);
    }
    const std::uint16_t* data() const {
        return reinterpret_cast<const std::uint16_t*>(units_);
    }
    bool valid(jsize len) const {
        return (len == 0 || units_ != nullptr) && !env_->ExceptionCheck();
    }

private:
    JNIEnv* env_;
    jstring value_;
    const jchar* units_ = nullptr;
};

}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_tools_NativeShellInspectJni_nativeDrivesUi(
        JNIEnv* env, jobject, jstring command) {
    if (command == nullptr) return -1;
    try {
        const jsize len = env->GetStringLength(command);
        if (env->ExceptionCheck() || len < 0 || len > kMaxCommandUnits) return -1;
        if (len == 0) return 0;
        Utf16Command input(env, command, len);
        if (!input.valid(len)) return -1;
        const int result = sx_shell_drives_ui(input.data(), static_cast<std::size_t>(len));
        if (result == 0 || result == 1) return static_cast<jint>(result);
        return -1;
    } catch (...) {
        return -1;
    }
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_suixing_agent_tools_NativeShellInspectJni_nativeInspectInputFx(
        JNIEnv* env, jobject, jstring command) {
    if (command == nullptr) return nullptr;
    try {
        const jsize len = env->GetStringLength(command);
        if (env->ExceptionCheck() || len < 0 || len > kMaxCommandUnits) return nullptr;
        if (len == 0) {
            jintArray empty = env->NewIntArray(1);
            if (empty == nullptr || env->ExceptionCheck()) return nullptr;
            const jint zero = 0;
            env->SetIntArrayRegion(empty, 0, 1, &zero);
            return env->ExceptionCheck() ? nullptr : empty;
        }
        Utf16Command input(env, command, len);
        if (!input.valid(len)) return nullptr;
        std::array<std::uint32_t, 9> words{};
        const int status = sx_shell_inspect_input_fx(
                input.data(), static_cast<std::size_t>(len), words.data());
        if (status == kCompatStatus || status != 0) return nullptr;
        const jsize count = words[0] == 0 ? 1 : 9;
        jintArray out = env->NewIntArray(count);
        if (out == nullptr || env->ExceptionCheck()) return nullptr;
        env->SetIntArrayRegion(out, 0, count, reinterpret_cast<const jint*>(words.data()));
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(out);
            return nullptr;
        }
        return out;
    } catch (const std::exception&) {
        return nullptr;
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_suixing_agent_tools_NativeShellInspectJni_nativePreInspect(
        JNIEnv* env, jobject, jstring command) {
    if (command == nullptr) return nullptr;
    try {
        const jsize len = env->GetStringLength(command);
        if (env->ExceptionCheck() || len < 0 || len > kMaxCommandUnits) return nullptr;
        if (len == 0) {
            jintArray empty = env->NewIntArray(1);
            if (empty == nullptr || env->ExceptionCheck()) return nullptr;
            const jint zero = 0;
            env->SetIntArrayRegion(empty, 0, 1, &zero);
            return env->ExceptionCheck() ? nullptr : empty;
        }
        Utf16Command input(env, command, len);
        if (!input.valid(len)) return nullptr;
        std::array<std::uint32_t, 9> words{};
        const int status = sx_shell_pre_inspect(
                input.data(), static_cast<std::size_t>(len), words.data());
        if (status == kCompatStatus || status != 0) return nullptr;
        const bool hasFxCoords = (words[0] & 0x3Fu) != 0u;
        const jsize count = hasFxCoords ? 9 : 1;
        jintArray out = env->NewIntArray(count);
        if (out == nullptr || env->ExceptionCheck()) return nullptr;
        env->SetIntArrayRegion(out, 0, count, reinterpret_cast<const jint*>(words.data()));
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(out);
            return nullptr;
        }
        return out;
    } catch (const std::exception&) {
        return nullptr;
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_suixing_agent_tools_NativeShellInspectJni_nativeParseSettingWrite(
        JNIEnv* env, jobject, jstring command) {
    if (command == nullptr) return nullptr;
    try {
        const jsize len = env->GetStringLength(command);
        if (env->ExceptionCheck() || len < 0 || len > kMaxCommandUnits) return nullptr;
        if (len == 0) {
            jintArray miss = env->NewIntArray(1);
            if (miss == nullptr || env->ExceptionCheck()) return nullptr;
            const jint zero = 0;
            env->SetIntArrayRegion(miss, 0, 1, &zero);
            return env->ExceptionCheck() ? nullptr : miss;
        }
        Utf16Command input(env, command, len);
        if (!input.valid(len)) return nullptr;
        std::array<std::uint32_t, 5> fields{};
        const int status = sx_shell_parse_setting_write(
                input.data(), static_cast<std::size_t>(len), fields.data());
        if (status < 0 || status > 1) return nullptr;
        if (status == 0) {
            jintArray miss = env->NewIntArray(1);
            if (miss == nullptr || env->ExceptionCheck()) return nullptr;
            const jint zero = 0;
            env->SetIntArrayRegion(miss, 0, 1, &zero);
            return env->ExceptionCheck() ? nullptr : miss;
        }
        jintArray out = env->NewIntArray(5);
        if (out == nullptr || env->ExceptionCheck()) return nullptr;
        env->SetIntArrayRegion(out, 0, 5, reinterpret_cast<const jint*>(fields.data()));
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(out);
            return nullptr;
        }
        return out;
    } catch (...) {
        return nullptr;
    }
}
