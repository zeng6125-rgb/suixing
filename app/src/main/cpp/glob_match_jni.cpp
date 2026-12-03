#include <jni.h>

#include <cstddef>
#include <cstdint>

extern "C" {
int sx_glob_name_matches(const std::uint16_t* pattern, std::size_t pattern_len,
                         const std::uint16_t* name, std::size_t name_len);
int sx_glob_path_matches(const std::uint16_t* pattern, std::size_t pattern_len,
                         const std::uint16_t* raw_path, std::size_t raw_path_len,
                         const std::uint16_t* base, std::size_t base_len);
int sx_glob_dir_prefix_matches(const std::uint16_t* pattern, std::size_t pattern_len,
                               const std::uint16_t* raw_path, std::size_t raw_path_len,
                               const std::uint16_t* base, std::size_t base_len);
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
    jstring source;
    const jchar* chars;
    jsize len;

    JStringChars(JNIEnv* e, jstring s)
        : env(e),
          source(s),
          chars(s != nullptr ? e->GetStringChars(s, nullptr) : nullptr),
          len(s != nullptr ? e->GetStringLength(s) : 0) {}

    JStringChars(const JStringChars&) = delete;
    JStringChars& operator=(const JStringChars&) = delete;

    ~JStringChars() {
        if (chars != nullptr && source != nullptr) {
            env->ReleaseStringChars(source, chars);
        }
    }
};

jint translateStatus(JNIEnv* env, int status, const char* contextMessage) {
    if (status == -4) return -1;
    if (status < 0) {
        throwJava(env, "java/io/IOException", contextMessage);
        return -2;
    }
    return static_cast<jint>(status);
}
}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_tools_NativeGlobJni_nativeNameMatches(
        JNIEnv* env, jobject, jstring pattern, jstring name) {
    if (pattern == nullptr || name == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null glob name arguments.");
        return -2;
    }
    JStringChars patView(env, pattern);
    if (env->ExceptionCheck() || (patView.len > 0 && patView.chars == nullptr)) return -2;
    JStringChars nameView(env, name);
    if (env->ExceptionCheck() || (nameView.len > 0 && nameView.chars == nullptr)) return -2;
    const int status = sx_glob_name_matches(
        reinterpret_cast<const std::uint16_t*>(patView.chars),
        static_cast<std::size_t>(patView.len),
        reinterpret_cast<const std::uint16_t*>(nameView.chars),
        static_cast<std::size_t>(nameView.len));
    return translateStatus(env, status, "Native glob name match failed.");
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_tools_NativeGlobJni_nativePathMatches(
        JNIEnv* env, jobject, jstring pattern, jstring rawPath, jstring base) {
    if (pattern == nullptr || rawPath == nullptr || base == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null glob path arguments.");
        return -2;
    }
    JStringChars patView(env, pattern);
    if (env->ExceptionCheck() || (patView.len > 0 && patView.chars == nullptr)) return -2;
    JStringChars pathView(env, rawPath);
    if (env->ExceptionCheck() || (pathView.len > 0 && pathView.chars == nullptr)) return -2;
    JStringChars baseView(env, base);
    if (env->ExceptionCheck() || (baseView.len > 0 && baseView.chars == nullptr)) return -2;
    const int status = sx_glob_path_matches(
        reinterpret_cast<const std::uint16_t*>(patView.chars),
        static_cast<std::size_t>(patView.len),
        reinterpret_cast<const std::uint16_t*>(pathView.chars),
        static_cast<std::size_t>(pathView.len),
        reinterpret_cast<const std::uint16_t*>(baseView.chars),
        static_cast<std::size_t>(baseView.len));
    return translateStatus(env, status, "Native glob path match failed.");
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_tools_NativeGlobJni_nativeDirPrefixMatches(
        JNIEnv* env, jobject, jstring pattern, jstring rawPath, jstring base) {
    if (pattern == nullptr || rawPath == nullptr || base == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null glob directory prefix arguments.");
        return -2;
    }
    JStringChars patView(env, pattern);
    if (env->ExceptionCheck() || (patView.len > 0 && patView.chars == nullptr)) return -2;
    JStringChars pathView(env, rawPath);
    if (env->ExceptionCheck() || (pathView.len > 0 && pathView.chars == nullptr)) return -2;
    JStringChars baseView(env, base);
    if (env->ExceptionCheck() || (baseView.len > 0 && baseView.chars == nullptr)) return -2;
    const int status = sx_glob_dir_prefix_matches(
        reinterpret_cast<const std::uint16_t*>(patView.chars),
        static_cast<std::size_t>(patView.len),
        reinterpret_cast<const std::uint16_t*>(pathView.chars),
        static_cast<std::size_t>(pathView.len),
        reinterpret_cast<const std::uint16_t*>(baseView.chars),
        static_cast<std::size_t>(baseView.len));
    return translateStatus(env, status, "Native glob directory prefix match failed.");
}
