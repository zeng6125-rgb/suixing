#include <jni.h>

#include <cstddef>
#include <cstdint>
#include <exception>
#include <new>
#include <vector>

extern "C" {
struct SearchBuffer { std::uint8_t* data; std::size_t len; };
int sx_skill_document(const std::uint16_t* text, std::size_t length, SearchBuffer* output);
int sx_skill_one_line(const std::uint16_t* text, std::size_t length,
                      std::int32_t limit, SearchBuffer* output);
int sx_skill_catalog(const std::uint8_t* request, std::size_t length, SearchBuffer* output);
std::int64_t sx_skill_header_end_offset(const std::uint16_t* text, std::size_t length, bool eof);
int sx_skill_compose(const std::uint16_t* id, std::size_t id_len,
                     const std::uint16_t* description, std::size_t description_len,
                     const std::uint16_t* body, std::size_t body_len,
                     SearchBuffer* output);
int sx_skill_source_of(const std::uint16_t* raw, std::size_t length);
int sx_skill_admission_policy(bool external, std::int32_t source_code);
int sx_skill_prune_state(const std::uint8_t* request, std::size_t length, SearchBuffer* output);
int sx_skill_sanitize_id(const std::uint16_t* id, std::size_t length, SearchBuffer* output);
int sx_skill_id_from_url(const std::uint8_t* request, std::size_t length, SearchBuffer* output);
void sx_search_free(std::uint8_t* data, std::size_t len);
}

namespace {
constexpr jsize kMaxUnits = 2 * 1024 * 1024;
constexpr jsize kMaxMetadataBytes = 8 * 1024 * 1024;
constexpr std::size_t kMaxStringBytes = 8 * 1024 * 1024;
constexpr std::size_t kMaxDocumentBytes = 32 + 4096 * 16;
static_assert(sizeof(jchar) == sizeof(std::uint16_t));

void throwJava(JNIEnv* env, const char* type, const char* message) {
    if (env->ExceptionCheck()) return;
    jclass exception = env->FindClass(type);
    if (exception == nullptr) return;
    env->ThrowNew(exception, message);
    env->DeleteLocalRef(exception);
}

struct RustResponse {
    SearchBuffer value{nullptr, 0};
    RustResponse() = default;
    RustResponse(const RustResponse&) = delete;
    RustResponse& operator=(const RustResponse&) = delete;
    ~RustResponse() { if (value.data != nullptr) sx_search_free(value.data, value.len); }
};

struct StringChars {
    JNIEnv* env;
    jstring text;
    jchar stack[512];
    const jchar* pinned = nullptr;
    const jchar* chars = nullptr;
    StringChars(JNIEnv* env, jstring text, jsize length) : env(env), text(text) {
        if (length <= 0) return;
        if (length <= 512) {
            env->GetStringRegion(text, 0, length, stack);
            if (!env->ExceptionCheck()) chars = stack;
        } else {
            pinned = env->GetStringChars(text, nullptr);
            if (!env->ExceptionCheck()) chars = pinned;
        }
    }
    StringChars(const StringChars&) = delete;
    StringChars& operator=(const StringChars&) = delete;
    ~StringChars() { if (pinned != nullptr) env->ReleaseStringChars(text, pinned); }
};

bool statusOk(JNIEnv* env, int status) {
    if (status == 0) return true;
    if (status != 4) {
        throwJava(env, "java/io/IOException", status == 3 ?
            "Native skill core panicked." : "Invalid native skill metadata.");
    }
    return false;
}

jstring stringResult(JNIEnv* env, const SearchBuffer& result) {
    if (result.len > kMaxStringBytes || result.len % 2 != 0 ||
            (result.len > 0 && result.data == nullptr)) {
        throwJava(env, "java/io/IOException", "Invalid native skill string buffer.");
        return nullptr;
    }
    // Decode raw UTF-16 units; neither valid pairs nor isolated surrogates are replaced.
    const std::size_t count = result.len / 2;
    if (count == 0) {
        const jchar empty = 0;
        return env->NewString(&empty, 0);
    }
    jchar stack[512];
    std::vector<jchar> heap;
    jchar* dst = stack;
    if (count > 512) {
        heap.resize(count);
        dst = heap.data();
    }
    for (std::size_t index = 0; index < count; ++index) {
        dst[index] = static_cast<jchar>(result.data[index * 2] |
            (static_cast<std::uint16_t>(result.data[index * 2 + 1]) << 8));
    }
    return env->NewString(dst, static_cast<jsize>(count));
}

void allocationFailure(JNIEnv* env) {
    throwJava(env, "java/lang/OutOfMemoryError", "Unable to allocate native skill metadata.");
}
}  // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_suixing_agent_skills_NativeSkillCatalogJni_nativeDocument(
        JNIEnv* env, jobject, jstring text) {
    if (text == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null skill document.");
        return nullptr;
    }
    const jsize length = env->GetStringLength(text);
    if (env->ExceptionCheck() || length > kMaxUnits) return nullptr;
    try {
        StringChars chars(env, text, length);
        if (env->ExceptionCheck() || (length > 0 && chars.chars == nullptr)) return nullptr;
        RustResponse response;
        const int status = sx_skill_document(reinterpret_cast<const std::uint16_t*>(chars.chars),
            static_cast<std::size_t>(length), &response.value);
        if (!statusOk(env, status)) return nullptr;
        if (response.value.data == nullptr || response.value.len < 32 || response.value.len > kMaxDocumentBytes) {
            throwJava(env, "java/io/IOException", "Invalid native skill document buffer.");
            return nullptr;
        }
        const auto size = static_cast<jsize>(response.value.len);
        jbyteArray result = env->NewByteArray(size);
        if (result == nullptr || env->ExceptionCheck()) return nullptr;
        env->SetByteArrayRegion(result, 0, size, reinterpret_cast<const jbyte*>(response.value.data));
        if (env->ExceptionCheck()) { env->DeleteLocalRef(result); return nullptr; }
        return result;
    } catch (const std::bad_alloc&) { allocationFailure(env); }
      catch (const std::exception&) { throwJava(env, "java/io/IOException", "Skill document bridge failed."); }
      catch (...) { throwJava(env, "java/io/IOException", "Unexpected skill document bridge failure."); }
    return nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_suixing_agent_skills_NativeSkillCatalogJni_nativeOneLine(
        JNIEnv* env, jobject, jstring text, jint limit) {
    if (text == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null skill summary.");
        return nullptr;
    }
    const jsize length = env->GetStringLength(text);
    if (env->ExceptionCheck() || length > kMaxUnits || limit < 0) return nullptr;
    try {
        StringChars chars(env, text, length);
        if (env->ExceptionCheck() || (length > 0 && chars.chars == nullptr)) return nullptr;
        RustResponse response;
        const int status = sx_skill_one_line(reinterpret_cast<const std::uint16_t*>(chars.chars),
            static_cast<std::size_t>(length), limit, &response.value);
        if (!statusOk(env, status)) return nullptr;
        return stringResult(env, response.value);
    } catch (const std::bad_alloc&) { allocationFailure(env); }
      catch (const std::exception&) { throwJava(env, "java/io/IOException", "Skill summary bridge failed."); }
      catch (...) { throwJava(env, "java/io/IOException", "Unexpected skill summary bridge failure."); }
    return nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_suixing_agent_skills_NativeSkillCatalogJni_nativeCatalog(
        JNIEnv* env, jobject, jbyteArray request) {
    if (request == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null skill catalogue metadata.");
        return nullptr;
    }
    const jsize length = env->GetArrayLength(request);
    if (env->ExceptionCheck() || length > kMaxMetadataBytes) return nullptr;
    if (length < 20) {
        throwJava(env, "java/io/IOException", "Incomplete skill catalogue metadata.");
        return nullptr;
    }
    try {
        const auto byteLen = static_cast<std::size_t>(length);
        std::uint8_t stack[4096];
        std::vector<std::uint8_t> heap;
        std::uint8_t* ptr = stack;
        if (byteLen > sizeof(stack)) {
            heap.resize(byteLen);
            ptr = heap.data();
        }
        env->GetByteArrayRegion(request, 0, length, reinterpret_cast<jbyte*>(ptr));
        if (env->ExceptionCheck()) return nullptr;
        RustResponse response;
        const int status = sx_skill_catalog(ptr, byteLen, &response.value);
        if (!statusOk(env, status)) return nullptr;
        return stringResult(env, response.value);
    } catch (const std::bad_alloc&) { allocationFailure(env); }
      catch (const std::exception&) { throwJava(env, "java/io/IOException", "Skill catalogue bridge failed."); }
      catch (...) { throwJava(env, "java/io/IOException", "Unexpected skill catalogue bridge failure."); }
    return nullptr;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_suixing_agent_skills_NativeSkillCatalogJni_nativeHeaderEndOffset(
        JNIEnv* env, jobject, jstring text, jboolean eof) {
    if (text == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null skill header.");
        return -1;
    }
    const jsize length = env->GetStringLength(text);
    if (env->ExceptionCheck() || length > kMaxUnits) return -1;
    StringChars chars(env, text, length);
    if (env->ExceptionCheck() || (length > 0 && chars.chars == nullptr)) return -1;
    const std::int64_t packed = sx_skill_header_end_offset(
        reinterpret_cast<const std::uint16_t*>(chars.chars),
        static_cast<std::size_t>(length),
        eof == JNI_TRUE);
    if (packed == -4) return -1;
    if (packed < 0) {
        throwJava(env, "java/io/IOException", "Native skill header scan failed.");
        return -1;
    }
    return static_cast<jlong>(packed);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_suixing_agent_skills_NativeSkillCatalogJni_nativeComposeSkill(
        JNIEnv* env, jobject, jstring id, jstring description, jstring body) {
    if (id == nullptr || description == nullptr || body == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null skill compose input.");
        return nullptr;
    }
    const jsize idLen = env->GetStringLength(id);
    const jsize descLen = env->GetStringLength(description);
    const jsize bodyLen = env->GetStringLength(body);
    if (env->ExceptionCheck() || idLen > kMaxUnits || descLen > kMaxUnits || bodyLen > kMaxUnits) {
        return nullptr;
    }
    try {
        StringChars idChars(env, id, idLen);
        if (env->ExceptionCheck() || (idLen > 0 && idChars.chars == nullptr)) return nullptr;
        StringChars descChars(env, description, descLen);
        if (env->ExceptionCheck() || (descLen > 0 && descChars.chars == nullptr)) return nullptr;
        StringChars bodyChars(env, body, bodyLen);
        if (env->ExceptionCheck() || (bodyLen > 0 && bodyChars.chars == nullptr)) return nullptr;
        RustResponse response;
        const int status = sx_skill_compose(
            reinterpret_cast<const std::uint16_t*>(idChars.chars), static_cast<std::size_t>(idLen),
            reinterpret_cast<const std::uint16_t*>(descChars.chars), static_cast<std::size_t>(descLen),
            reinterpret_cast<const std::uint16_t*>(bodyChars.chars), static_cast<std::size_t>(bodyLen),
            &response.value);
        if (!statusOk(env, status)) return nullptr;
        return stringResult(env, response.value);
    } catch (const std::bad_alloc&) { allocationFailure(env); }
      catch (const std::exception&) { throwJava(env, "java/io/IOException", "Skill compose bridge failed."); }
      catch (...) { throwJava(env, "java/io/IOException", "Unexpected skill compose bridge failure."); }
    return nullptr;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_skills_NativeSkillCatalogJni_nativeSkillSourceOf(
        JNIEnv* env, jobject, jstring raw) {
    if (raw == nullptr) return -1;
    const jsize length = env->GetStringLength(raw);
    if (env->ExceptionCheck() || length > kMaxUnits) return -1;
    StringChars chars(env, raw, length);
    if (env->ExceptionCheck() || (length > 0 && chars.chars == nullptr)) return -2;
    const int code = sx_skill_source_of(
        reinterpret_cast<const std::uint16_t*>(chars.chars),
        static_cast<std::size_t>(length));
    if (code == -4) return -1;
    if (code < 0) {
        throwJava(env, "java/io/IOException", "Native skill source parse failed.");
        return -2;
    }
    return static_cast<jint>(code);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_skills_NativeSkillCatalogJni_nativeSkillAdmissionPolicy(
        JNIEnv* env, jobject, jboolean external, jint sourceCode) {
    const int bits = sx_skill_admission_policy(external == JNI_TRUE, static_cast<std::int32_t>(sourceCode));
    if (bits < 0) {
        throwJava(env, "java/lang/IllegalArgumentException", "Invalid skill admission policy input.");
        return -1;
    }
    return static_cast<jint>(bits);
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_suixing_agent_skills_NativeSkillCatalogJni_nativePruneSkillState(
        JNIEnv* env, jobject, jbyteArray request) {
    if (request == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null skill prune request.");
        return nullptr;
    }
    const jsize length = env->GetArrayLength(request);
    if (env->ExceptionCheck() || length > kMaxMetadataBytes) return nullptr;
    if (length < 16) {
        throwJava(env, "java/io/IOException", "Incomplete skill prune request.");
        return nullptr;
    }
    try {
        const auto byteLen = static_cast<std::size_t>(length);
        std::uint8_t stack[4096];
        std::vector<std::uint8_t> heap;
        std::uint8_t* ptr = stack;
        if (byteLen > sizeof(stack)) {
            heap.resize(byteLen);
            ptr = heap.data();
        }
        env->GetByteArrayRegion(request, 0, length, reinterpret_cast<jbyte*>(ptr));
        if (env->ExceptionCheck()) return nullptr;
        RustResponse response;
        const int status = sx_skill_prune_state(ptr, byteLen, &response.value);
        if (!statusOk(env, status)) return nullptr;
        if (response.value.data == nullptr || response.value.len < 8 ||
                response.value.len % 4 != 0 || response.value.len > kMaxMetadataBytes) {
            throwJava(env, "java/io/IOException", "Invalid native skill prune buffer.");
            return nullptr;
        }
        const std::size_t count = response.value.len / 4;
        jint wordStack[256];
        std::vector<jint> wordHeap;
        jint* words = wordStack;
        if (count > 256) {
            wordHeap.resize(count);
            words = wordHeap.data();
        }
        for (std::size_t i = 0; i < count; ++i) {
            const std::uint32_t rawWord =
                static_cast<std::uint32_t>(response.value.data[i * 4]) |
                (static_cast<std::uint32_t>(response.value.data[i * 4 + 1]) << 8) |
                (static_cast<std::uint32_t>(response.value.data[i * 4 + 2]) << 16) |
                (static_cast<std::uint32_t>(response.value.data[i * 4 + 3]) << 24);
            words[i] = static_cast<jint>(static_cast<std::int32_t>(rawWord));
        }
        jintArray result = env->NewIntArray(static_cast<jsize>(count));
        if (result == nullptr || env->ExceptionCheck()) return nullptr;
        env->SetIntArrayRegion(result, 0, static_cast<jsize>(count), words);
        if (env->ExceptionCheck()) { env->DeleteLocalRef(result); return nullptr; }
        return result;
    } catch (const std::bad_alloc&) { allocationFailure(env); }
      catch (const std::exception&) { throwJava(env, "java/io/IOException", "Skill prune bridge failed."); }
      catch (...) { throwJava(env, "java/io/IOException", "Unexpected skill prune bridge failure."); }
    return nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_suixing_agent_skills_NativeSkillCatalogJni_nativeSanitizeSkillId(
        JNIEnv* env, jobject, jstring id) {
    if (id == nullptr) return nullptr;
    const jsize length = env->GetStringLength(id);
    if (env->ExceptionCheck() || length > kMaxUnits) return nullptr;
    try {
        StringChars chars(env, id, length);
        if (env->ExceptionCheck() || (length > 0 && chars.chars == nullptr)) return nullptr;
        RustResponse response;
        const int status = sx_skill_sanitize_id(
            reinterpret_cast<const std::uint16_t*>(chars.chars),
            static_cast<std::size_t>(length),
            &response.value);
        if (!statusOk(env, status)) return nullptr;
        return stringResult(env, response.value);
    } catch (const std::bad_alloc&) { allocationFailure(env); }
      catch (const std::exception&) { throwJava(env, "java/io/IOException", "Skill id sanitize bridge failed."); }
      catch (...) { throwJava(env, "java/io/IOException", "Unexpected skill id sanitize bridge failure."); }
    return nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_suixing_agent_skills_NativeSkillCatalogJni_nativeSkillIdFromUrl(
        JNIEnv* env, jobject, jbyteArray request) {
    if (request == nullptr) return nullptr;
    const jsize length = env->GetArrayLength(request);
    if (env->ExceptionCheck() || length < 12 || length > kMaxMetadataBytes) return nullptr;
    try {
        const auto byteLen = static_cast<std::size_t>(length);
        std::uint8_t stack[1024];
        std::vector<std::uint8_t> heap;
        std::uint8_t* ptr = stack;
        if (byteLen > sizeof(stack)) {
            heap.resize(byteLen);
            ptr = heap.data();
        }
        env->GetByteArrayRegion(request, 0, length, reinterpret_cast<jbyte*>(ptr));
        if (env->ExceptionCheck()) return nullptr;
        RustResponse response;
        const int status = sx_skill_id_from_url(ptr, byteLen, &response.value);
        if (!statusOk(env, status)) return nullptr;
        return stringResult(env, response.value);
    } catch (const std::bad_alloc&) { allocationFailure(env); }
      catch (const std::exception&) { throwJava(env, "java/io/IOException", "Skill URL id bridge failed."); }
      catch (...) { throwJava(env, "java/io/IOException", "Unexpected skill URL id bridge failure."); }
    return nullptr;
}
