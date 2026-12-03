#include <jni.h>

#include <array>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <limits>
#include <new>
#include <vector>

extern "C" {
struct SearchBuffer {
    std::uint8_t* data;
    std::size_t len;
};
void sx_search_free(std::uint8_t* data, std::size_t len);
int sx_release_relation(const std::uint16_t* current, std::size_t current_len,
                        const std::uint16_t* published, std::size_t published_len,
                        std::int32_t* out_words, std::size_t out_len);
int sx_transcript_redaction_kind(const std::uint16_t* tool_name, std::size_t tool_len);
int sx_transcript_command_plan(const std::uint16_t* text, std::size_t text_len,
                               const std::uint16_t* tool_name, std::size_t tool_len,
                               std::int32_t* out_words, std::size_t out_len);
int sx_is_private_host(const std::uint16_t* host, std::size_t host_len);
int sx_is_sensitive_header_name(const std::uint16_t* name, std::size_t name_len);
std::int64_t sx_local_host_span(const std::uint16_t* url, std::size_t url_len);
int sx_is_local_host(const std::uint16_t* host, std::size_t host_len);
int sx_is_local_target(const std::uint16_t* url, std::size_t url_len);
int sx_parse_schedule_hms(const std::uint16_t* text, std::size_t text_len);
std::int64_t sx_parse_local_moment(const std::uint16_t* text, std::size_t text_len);
int sx_parse_window_tokens(const std::uint16_t* text, std::size_t text_len);
int sx_suggested_context_window(const std::uint16_t* model, std::size_t model_len);
int sx_parse_retry_after(const std::uint16_t* header, std::size_t header_len,
                         std::int32_t min_seconds, std::int32_t max_seconds);
int sx_full_diagnostic_allowed(std::int64_t marker_modified_at, std::int64_t now);
int sx_stale_diagnostic_file(std::int64_t modified_at, std::int64_t now);
int sx_has_provider_details(const std::uint16_t* id, std::size_t id_len,
                            const std::uint16_t* name, std::size_t name_len,
                            const std::uint16_t* base_url, std::size_t base_url_len);
int sx_data_transcript_active(const std::uint16_t* pool, std::size_t pool_units,
                              const std::uint32_t* msg_spans, const std::uint8_t* msg_flags,
                              std::size_t msg_count, const std::uint32_t* active_spans,
                              std::size_t active_count, bool has_pending, std::size_t pending_off,
                              std::size_t pending_len, SearchBuffer* output);
int sx_data_transcript_chosen_runs(const std::uint16_t* pool, std::size_t pool_units,
                                   const std::uint32_t* msg_spans, const std::uint8_t* msg_flags,
                                   std::size_t msg_count, const std::uint32_t* active_spans,
                                   std::size_t active_count, bool has_pending,
                                   std::size_t pending_off, std::size_t pending_len,
                                   SearchBuffer* output);
int sx_data_transcript_without_last(const std::uint16_t* pool, std::size_t pool_units,
                                    const std::uint32_t* msg_spans, const std::uint8_t* msg_flags,
                                    std::size_t msg_count, SearchBuffer* output);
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
}  // namespace

extern "C" JNIEXPORT jintArray JNICALL
Java_com_suixing_agent_data_NativeDomainRulesJni_nativeReleaseRelation(
        JNIEnv* env, jobject, jstring current, jstring published) {
    if (current == nullptr || published == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null version string.");
        return nullptr;
    }
    JStringChars curView(env, current);
    if (env->ExceptionCheck() || (curView.len > 0 && curView.chars == nullptr)) return nullptr;
    JStringChars pubView(env, published);
    if (env->ExceptionCheck() || (pubView.len > 0 && pubView.chars == nullptr)) return nullptr;

    std::array<std::int32_t, 2> words{};
    const int status = sx_release_relation(
        reinterpret_cast<const std::uint16_t*>(curView.chars),
        static_cast<std::size_t>(curView.len),
        reinterpret_cast<const std::uint16_t*>(pubView.chars),
        static_cast<std::size_t>(pubView.len),
        words.data(),
        words.size());
    if (status == 4) return nullptr;
    if (status != 0) {
        throwJava(
            env,
            "java/io/IOException",
            status == 3 ? "Native release relation panicked." : "Native release relation failed.");
        return nullptr;
    }
    jintArray result = env->NewIntArray(static_cast<jsize>(words.size()));
    if (result == nullptr || env->ExceptionCheck()) return nullptr;
    env->SetIntArrayRegion(
        result, 0, static_cast<jsize>(words.size()), reinterpret_cast<const jint*>(words.data()));
    if (env->ExceptionCheck()) {
        env->DeleteLocalRef(result);
        return nullptr;
    }
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeDomainRulesJni_nativeRedactionKind(
        JNIEnv* env, jobject, jstring toolName) {
    if (toolName == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null tool name.");
        return -2;
    }
    JStringChars toolView(env, toolName);
    if (env->ExceptionCheck() || (toolView.len > 0 && toolView.chars == nullptr)) return -2;
    const int kind = sx_transcript_redaction_kind(
        reinterpret_cast<const std::uint16_t*>(toolView.chars),
        static_cast<std::size_t>(toolView.len));
    if (kind == -4) return -1;
    if (kind < 0) {
        throwJava(env, "java/io/IOException", "Native transcript redaction failed.");
        return -2;
    }
    return static_cast<jint>(kind);
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_suixing_agent_data_NativeDomainRulesJni_nativeCommandPlan(
        JNIEnv* env, jobject, jstring text, jstring toolName) {
    if (text == nullptr || toolName == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null command redaction inputs.");
        return nullptr;
    }
    JStringChars toolView(env, toolName);
    if (env->ExceptionCheck() || (toolView.len > 0 && toolView.chars == nullptr)) return nullptr;
    JStringChars textView(env, text);
    if (env->ExceptionCheck() || (textView.len > 0 && textView.chars == nullptr)) return nullptr;

    std::array<std::int32_t, 2> words{};
    const int status = sx_transcript_command_plan(
        reinterpret_cast<const std::uint16_t*>(textView.chars),
        static_cast<std::size_t>(textView.len),
        reinterpret_cast<const std::uint16_t*>(toolView.chars),
        static_cast<std::size_t>(toolView.len),
        words.data(),
        words.size());
    if (status == 4) return nullptr;
    if (status != 0) {
        throwJava(env, "java/io/IOException", "Native command redaction failed.");
        return nullptr;
    }
    jintArray result = env->NewIntArray(static_cast<jsize>(words.size()));
    if (result == nullptr || env->ExceptionCheck()) return nullptr;
    env->SetIntArrayRegion(
        result, 0, static_cast<jsize>(words.size()), reinterpret_cast<const jint*>(words.data()));
    if (env->ExceptionCheck()) {
        env->DeleteLocalRef(result);
        return nullptr;
    }
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeDomainRulesJni_nativePrivateHost(
        JNIEnv* env, jobject, jstring host) {
    if (host == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null host string.");
        return -2;
    }
    JStringChars hostView(env, host);
    if (env->ExceptionCheck() || (hostView.len > 0 && hostView.chars == nullptr)) return -2;
    const int status = sx_is_private_host(
        reinterpret_cast<const std::uint16_t*>(hostView.chars),
        static_cast<std::size_t>(hostView.len));
    if (status == -4) return -1;
    if (status < 0) {
        throwJava(env, "java/io/IOException", "Native host security check failed.");
        return -2;
    }
    return static_cast<jint>(status);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeDomainRulesJni_nativeSensitiveHeaderName(
        JNIEnv* env, jobject, jstring name) {
    if (name == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null header name.");
        return -2;
    }
    JStringChars nameView(env, name);
    if (env->ExceptionCheck() || (nameView.len > 0 && nameView.chars == nullptr)) return -2;
    const int status = sx_is_sensitive_header_name(
        reinterpret_cast<const std::uint16_t*>(nameView.chars),
        static_cast<std::size_t>(nameView.len));
    if (status == -4) return -1;
    if (status < 0) {
        throwJava(env, "java/io/IOException", "Native header sensitivity check failed.");
        return -2;
    }
    return static_cast<jint>(status);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_suixing_agent_data_NativeDomainRulesJni_nativeLocalHostSpan(
        JNIEnv* env, jobject, jstring url) {
    if (url == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null url string.");
        return -2;
    }
    JStringChars urlView(env, url);
    if (env->ExceptionCheck() || (urlView.len > 0 && urlView.chars == nullptr)) return -2;
    const std::int64_t packed = sx_local_host_span(
        reinterpret_cast<const std::uint16_t*>(urlView.chars),
        static_cast<std::size_t>(urlView.len));
    if (packed == -4) return -1;
    if (packed < 0) {
        throwJava(env, "java/io/IOException", "Native local host extraction failed.");
        return -2;
    }
    return static_cast<jlong>(packed);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeDomainRulesJni_nativeIsLocalHost(
        JNIEnv* env, jobject, jstring host) {
    if (host == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null host string.");
        return -2;
    }
    JStringChars hostView(env, host);
    if (env->ExceptionCheck() || (hostView.len > 0 && hostView.chars == nullptr)) return -2;
    const int status = sx_is_local_host(
        reinterpret_cast<const std::uint16_t*>(hostView.chars),
        static_cast<std::size_t>(hostView.len));
    if (status == -4) return -1;
    if (status < 0) {
        throwJava(env, "java/io/IOException", "Native local host check failed.");
        return -2;
    }
    return static_cast<jint>(status);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeDomainRulesJni_nativeIsLocalTarget(
        JNIEnv* env, jobject, jstring url) {
    if (url == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null url string.");
        return -2;
    }
    JStringChars urlView(env, url);
    if (env->ExceptionCheck() || (urlView.len > 0 && urlView.chars == nullptr)) return -2;
    const int status = sx_is_local_target(
        reinterpret_cast<const std::uint16_t*>(urlView.chars),
        static_cast<std::size_t>(urlView.len));
    if (status == -4) return -1;
    if (status < 0) {
        throwJava(env, "java/io/IOException", "Native local target check failed.");
        return -2;
    }
    return static_cast<jint>(status);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeDomainRulesJni_nativeParseScheduleHms(
        JNIEnv* env, jobject, jstring text) {
    if (text == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null schedule time string.");
        return -2;
    }
    JStringChars view(env, text);
    if (env->ExceptionCheck() || (view.len > 0 && view.chars == nullptr)) return -2;
    const int status = sx_parse_schedule_hms(
        reinterpret_cast<const std::uint16_t*>(view.chars),
        static_cast<std::size_t>(view.len));
    if (status == -4) return -2;
    if (status < -1) {
        throwJava(env, "java/io/IOException", "Native schedule time parse failed.");
        return -2;
    }
    return static_cast<jint>(status);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_suixing_agent_data_NativeDomainRulesJni_nativeParseLocalMoment(
        JNIEnv* env, jobject, jstring text) {
    if (text == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null schedule moment string.");
        return -2;
    }
    JStringChars view(env, text);
    if (env->ExceptionCheck() || (view.len > 0 && view.chars == nullptr)) return -2;
    const std::int64_t packed = sx_parse_local_moment(
        reinterpret_cast<const std::uint16_t*>(view.chars),
        static_cast<std::size_t>(view.len));
    if (packed == -4) return -2;
    if (packed < -1) {
        throwJava(env, "java/io/IOException", "Native local moment parse failed.");
        return -2;
    }
    return static_cast<jlong>(packed);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeDomainRulesJni_nativeParseWindowTokens(
        JNIEnv* env, jobject, jstring text) {
    if (text == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null window tokens string.");
        return -2;
    }
    JStringChars view(env, text);
    if (env->ExceptionCheck() || (view.len > 0 && view.chars == nullptr)) return -2;
    const int status = sx_parse_window_tokens(
        reinterpret_cast<const std::uint16_t*>(view.chars),
        static_cast<std::size_t>(view.len));
    if (status == -4) return -2;
    if (status < -1) {
        throwJava(env, "java/io/IOException", "Native window token parse failed.");
        return -2;
    }
    return static_cast<jint>(status);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeDomainRulesJni_nativeSuggestedContextWindow(
        JNIEnv* env, jobject, jstring model) {
    if (model == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null model id string.");
        return -2;
    }
    JStringChars view(env, model);
    if (env->ExceptionCheck() || (view.len > 0 && view.chars == nullptr)) return -2;
    const int status = sx_suggested_context_window(
        reinterpret_cast<const std::uint16_t*>(view.chars),
        static_cast<std::size_t>(view.len));
    if (status == -4) return -2;
    if (status < -1) {
        throwJava(env, "java/io/IOException", "Native context window suggestion failed.");
        return -2;
    }
    return static_cast<jint>(status);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeDomainRulesJni_nativeParseRetryAfter(
        JNIEnv* env, jobject, jstring header, jint minSeconds, jint maxSeconds) {
    if (header == nullptr) return -1;
    JStringChars view(env, header);
    if (env->ExceptionCheck() || (view.len > 0 && view.chars == nullptr)) return -2;
    const int status = sx_parse_retry_after(
        reinterpret_cast<const std::uint16_t*>(view.chars),
        static_cast<std::size_t>(view.len),
        static_cast<std::int32_t>(minSeconds),
        static_cast<std::int32_t>(maxSeconds));
    if (status == -4) return -2;
    if (status < -1) {
        throwJava(env, "java/io/IOException", "Native retry-after parse failed.");
        return -2;
    }
    return static_cast<jint>(status);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeDomainRulesJni_nativeFullDiagnosticAllowed(
        JNIEnv*, jobject, jlong markerModifiedAt, jlong now) {
    return static_cast<jint>(sx_full_diagnostic_allowed(
        static_cast<std::int64_t>(markerModifiedAt), static_cast<std::int64_t>(now)));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeDomainRulesJni_nativeStaleDiagnosticFile(
        JNIEnv*, jobject, jlong modifiedAt, jlong now) {
    return static_cast<jint>(sx_stale_diagnostic_file(
        static_cast<std::int64_t>(modifiedAt), static_cast<std::int64_t>(now)));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_suixing_agent_data_NativeDomainRulesJni_nativeHasProviderDetails(
        JNIEnv* env, jobject, jstring id, jstring name, jstring baseUrl) {
    if (id == nullptr || name == nullptr || baseUrl == nullptr) {
        throwJava(env, "java/lang/IllegalArgumentException", "Null provider detail string.");
        return -2;
    }
    JStringChars idView(env, id);
    if (env->ExceptionCheck() || (idView.len > 0 && idView.chars == nullptr)) return -2;
    JStringChars nameView(env, name);
    if (env->ExceptionCheck() || (nameView.len > 0 && nameView.chars == nullptr)) return -2;
    JStringChars baseView(env, baseUrl);
    if (env->ExceptionCheck() || (baseView.len > 0 && baseView.chars == nullptr)) return -2;
    const int status = sx_has_provider_details(
        reinterpret_cast<const std::uint16_t*>(idView.chars), static_cast<std::size_t>(idView.len),
        reinterpret_cast<const std::uint16_t*>(nameView.chars), static_cast<std::size_t>(nameView.len),
        reinterpret_cast<const std::uint16_t*>(baseView.chars), static_cast<std::size_t>(baseView.len));
    if (status == -4) return -1;
    if (status < 0) {
        throwJava(env, "java/io/IOException", "Native provider detail check failed.");
        return -2;
    }
    return static_cast<jint>(status);
}

namespace {
constexpr std::size_t kMaxTranscriptPoolUnits = 16U * 1024U * 1024U;
constexpr jsize kMaxTranscriptRows = 131072;

struct DataSearchResponse {
    SearchBuffer value{nullptr, 0};
    DataSearchResponse() = default;
    DataSearchResponse(const DataSearchResponse&) = delete;
    DataSearchResponse& operator=(const DataSearchResponse&) = delete;
    ~DataSearchResponse() {
        if (value.data != nullptr) sx_search_free(value.data, value.len);
    }
};

bool appendJString(JNIEnv* env, jstring value, std::vector<std::uint16_t>& pool,
                   std::uint32_t& outOff, std::uint32_t& outLen) {
    if (value == nullptr) {
        outOff = 0;
        outLen = 0;
        return true;
    }
    const jsize length = env->GetStringLength(value);
    if (env->ExceptionCheck() || length < 0) return false;
    const auto ulen = static_cast<std::size_t>(length);
    if (ulen > kMaxTranscriptPoolUnits - pool.size()) return false;
    outOff = static_cast<std::uint32_t>(pool.size());
    outLen = static_cast<std::uint32_t>(ulen);
    if (ulen > 0) {
        pool.resize(pool.size() + ulen);
        env->GetStringRegion(value, 0, length, reinterpret_cast<jchar*>(pool.data() + outOff));
        if (env->ExceptionCheck()) return false;
    }
    return true;
}

bool appendStringPairArray(JNIEnv* env, jobjectArray first, jobjectArray second, bool allowSecondNull,
                           std::size_t count, std::vector<std::uint16_t>& pool,
                           std::vector<std::uint32_t>& outSpans) {
    outSpans.reserve(outSpans.size() + count * 4);
    for (jsize i = 0; i < static_cast<jsize>(count); ++i) {
        auto s0 = static_cast<jstring>(env->GetObjectArrayElement(first, i));
        if (env->ExceptionCheck() || s0 == nullptr) {
            if (s0 != nullptr) env->DeleteLocalRef(s0);
            return false;
        }
        std::uint32_t off0 = 0;
        std::uint32_t len0 = 0;
        const bool ok0 = appendJString(env, s0, pool, off0, len0);
        env->DeleteLocalRef(s0);
        if (!ok0) return false;

        auto s1 = static_cast<jstring>(env->GetObjectArrayElement(second, i));
        if (env->ExceptionCheck() || (!allowSecondNull && s1 == nullptr)) {
            if (s1 != nullptr) env->DeleteLocalRef(s1);
            return false;
        }
        std::uint32_t off1 = 0;
        std::uint32_t len1 = 0;
        const bool ok1 = appendJString(env, s1, pool, off1, len1);
        if (s1 != nullptr) env->DeleteLocalRef(s1);
        if (!ok1) return false;

        outSpans.push_back(off0);
        outSpans.push_back(len0);
        outSpans.push_back(off1);
        outSpans.push_back(len1);
    }
    return true;
}

jintArray finishU32IntArray(JNIEnv* env, int status, const SearchBuffer& buf) {
    if (status != 0 || (buf.len & 3U) != 0U) return nullptr;
    const std::size_t count = buf.len / 4U;
    if (count > static_cast<std::size_t>(std::numeric_limits<jsize>::max())) return nullptr;
    if (count > 0 && buf.data == nullptr) return nullptr;
    jintArray out = env->NewIntArray(static_cast<jsize>(count));
    if (out == nullptr || env->ExceptionCheck()) return nullptr;
    if (count > 0) {
        std::vector<jint> aligned(count);
        std::memcpy(aligned.data(), buf.data, buf.len);
        env->SetIntArrayRegion(out, 0, static_cast<jsize>(count), aligned.data());
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(out);
            return nullptr;
        }
    }
    return out;
}

jintArray runTranscriptProjection(JNIEnv* env, jobjectArray ids, jobjectArray runIds,
                                  jbyteArray flags, jobjectArray activeTurns,
                                  jobjectArray activeRuns, jstring pendingRun, bool wantChosen) {
    if (ids == nullptr || runIds == nullptr || flags == nullptr || activeTurns == nullptr ||
        activeRuns == nullptr || env->ExceptionCheck()) {
        return nullptr;
    }
    const jsize msgCount = env->GetArrayLength(ids);
    const jsize runCount = env->GetArrayLength(runIds);
    const jsize flagCount = env->GetArrayLength(flags);
    const jsize activeCount = env->GetArrayLength(activeTurns);
    const jsize activeRunCount = env->GetArrayLength(activeRuns);
    if (env->ExceptionCheck() || msgCount < 0 || msgCount > kMaxTranscriptRows ||
        runCount != msgCount || flagCount != msgCount ||
        activeCount < 0 || activeCount > kMaxTranscriptRows || activeRunCount != activeCount) {
        return nullptr;
    }
    try {
        std::vector<std::uint16_t> pool;
        pool.reserve(static_cast<std::size_t>(msgCount) * 24U +
                     static_cast<std::size_t>(activeCount) * 24U);
        std::vector<std::uint32_t> msgSpans;
        if (!appendStringPairArray(env, ids, runIds, true, static_cast<std::size_t>(msgCount),
                                   pool, msgSpans)) {
            return nullptr;
        }
        std::vector<std::uint32_t> activeSpans;
        if (!appendStringPairArray(env, activeTurns, activeRuns, false,
                                   static_cast<std::size_t>(activeCount), pool, activeSpans)) {
            return nullptr;
        }
        std::uint32_t pendingOff = 0;
        std::uint32_t pendingLen = 0;
        const bool hasPending = (pendingRun != nullptr);
        if (hasPending && !appendJString(env, pendingRun, pool, pendingOff, pendingLen)) {
            return nullptr;
        }
        std::vector<std::uint8_t> flagVec(static_cast<std::size_t>(msgCount));
        if (msgCount > 0) {
            env->GetByteArrayRegion(flags, 0, msgCount,
                                    reinterpret_cast<jbyte*>(flagVec.data()));
            if (env->ExceptionCheck()) return nullptr;
        }
        DataSearchResponse response;
        const int status = (wantChosen ? sx_data_transcript_chosen_runs : sx_data_transcript_active)(
            pool.data(), pool.size(), msgSpans.data(), flagVec.data(),
            static_cast<std::size_t>(msgCount), activeSpans.data(),
            static_cast<std::size_t>(activeCount), hasPending, pendingOff, pendingLen,
            &response.value);
        return finishU32IntArray(env, status, response.value);
    } catch (...) {
        return nullptr;
    }
}
}  // namespace

extern "C" JNIEXPORT jintArray JNICALL
Java_com_suixing_agent_data_NativeDataPlanJni_nativeActiveIndices(
        JNIEnv* env, jobject, jobjectArray ids, jobjectArray runIds, jbyteArray flags,
        jobjectArray activeTurns, jobjectArray activeRuns, jstring pendingRun) {
    return runTranscriptProjection(env, ids, runIds, flags, activeTurns, activeRuns, pendingRun, false);
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_suixing_agent_data_NativeDataPlanJni_nativeChosenRunPairs(
        JNIEnv* env, jobject, jobjectArray ids, jobjectArray runIds, jbyteArray flags,
        jobjectArray activeTurns, jobjectArray activeRuns, jstring pendingRun) {
    return runTranscriptProjection(env, ids, runIds, flags, activeTurns, activeRuns, pendingRun, true);
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_suixing_agent_data_NativeDataPlanJni_nativeWithoutLastIndices(
        JNIEnv* env, jobject, jobjectArray ids, jbyteArray flags) {
    if (ids == nullptr || flags == nullptr || env->ExceptionCheck()) return nullptr;
    const jsize msgCount = env->GetArrayLength(ids);
    const jsize flagCount = env->GetArrayLength(flags);
    if (env->ExceptionCheck() || msgCount < 0 || msgCount > kMaxTranscriptRows ||
        flagCount != msgCount) {
        return nullptr;
    }
    try {
        std::vector<std::uint16_t> pool;
        pool.reserve(static_cast<std::size_t>(msgCount) * 16U);
        std::vector<std::uint32_t> msgSpans;
        msgSpans.reserve(static_cast<std::size_t>(msgCount) * 2U);
        for (jsize i = 0; i < msgCount; ++i) {
            auto s = static_cast<jstring>(env->GetObjectArrayElement(ids, i));
            if (env->ExceptionCheck() || s == nullptr) {
                if (s != nullptr) env->DeleteLocalRef(s);
                return nullptr;
            }
            std::uint32_t off = 0;
            std::uint32_t len = 0;
            const bool ok = appendJString(env, s, pool, off, len);
            env->DeleteLocalRef(s);
            if (!ok) return nullptr;
            msgSpans.push_back(off);
            msgSpans.push_back(len);
        }
        std::vector<std::uint8_t> flagVec(static_cast<std::size_t>(msgCount));
        if (msgCount > 0) {
            env->GetByteArrayRegion(flags, 0, msgCount,
                                    reinterpret_cast<jbyte*>(flagVec.data()));
            if (env->ExceptionCheck()) return nullptr;
        }
        DataSearchResponse response;
        const int status = sx_data_transcript_without_last(
            pool.data(), pool.size(), msgSpans.data(), flagVec.data(),
            static_cast<std::size_t>(msgCount), &response.value);
        return finishU32IntArray(env, status, response.value);
    } catch (...) {
        return nullptr;
    }
}
