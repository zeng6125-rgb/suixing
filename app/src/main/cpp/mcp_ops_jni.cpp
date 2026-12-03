#include <jni.h>

#include <cstddef>
#include <cstdint>
#include <vector>

extern "C" {
struct SearchBuffer {
    std::uint8_t* data;
    std::size_t len;
};
int sx_mcp_split_command(const std::uint16_t* input, std::size_t len, SearchBuffer* output);
int sx_mcp_parse_kv_lines(const std::uint16_t* input, std::size_t len, std::uint16_t sep,
                          SearchBuffer* output);
int sx_mcp_tool_name(const std::uint16_t* server, std::size_t server_len,
                     const std::uint16_t* tool, std::size_t tool_len,
                     SearchBuffer* output);
void sx_search_free(std::uint8_t* data, std::size_t len);
}

namespace {
constexpr jsize kMaxInputUnits = 1024 * 1024;
constexpr std::size_t kMaxOutputBytes = 16 * 1024 * 1024;
static_assert(sizeof(jchar) == sizeof(std::uint16_t));

struct RustResponse {
    SearchBuffer value{nullptr, 0};
    RustResponse() = default;
    RustResponse(const RustResponse&) = delete;
    RustResponse& operator=(const RustResponse&) = delete;
    ~RustResponse() {
        if (value.data != nullptr) sx_search_free(value.data, value.len);
    }
};

template <std::size_t StackCap>
bool loadUtf16(JNIEnv* env, jstring str, jchar (&stack)[StackCap], std::vector<jchar>& heap,
               const std::uint16_t*& outPtr, std::size_t& outLen) {
    if (str == nullptr || env->ExceptionCheck()) return false;
    const jsize length = env->GetStringLength(str);
    if (env->ExceptionCheck() || length < 0 || length > kMaxInputUnits) return false;
    outLen = static_cast<std::size_t>(length);
    if (outLen == 0) {
        outPtr = reinterpret_cast<const std::uint16_t*>(stack);
        return true;
    }
    jchar* dst = stack;
    if (outLen > StackCap) {
        heap.resize(outLen);
        dst = heap.data();
    }
    env->GetStringRegion(str, 0, length, dst);
    if (env->ExceptionCheck()) return false;
    outPtr = reinterpret_cast<const std::uint16_t*>(dst);
    return true;
}

bool readU32Le(const std::uint8_t* data, std::size_t len, std::size_t& pos, std::uint32_t& out) {
    if (len - pos < 4) return false;
    out = static_cast<std::uint32_t>(data[pos]) |
          (static_cast<std::uint32_t>(data[pos + 1]) << 8) |
          (static_cast<std::uint32_t>(data[pos + 2]) << 16) |
          (static_cast<std::uint32_t>(data[pos + 3]) << 24);
    pos += 4;
    return true;
}

jstring decodeUtf16LeString(JNIEnv* env, const std::uint8_t* bytes, std::size_t unitCount,
                            std::vector<jchar>& scratch) {
    if (unitCount == 0) {
        const jchar empty = 0;
        return env->NewString(&empty, 0);
    }
    scratch.resize(unitCount);
    for (std::size_t i = 0; i < unitCount; ++i) {
        scratch[i] = static_cast<jchar>(
            static_cast<std::uint16_t>(bytes[i * 2]) |
            (static_cast<std::uint16_t>(bytes[i * 2 + 1]) << 8));
    }
    return env->NewString(scratch.data(), static_cast<jsize>(unitCount));
}

jobjectArray decodeStringArray(JNIEnv* env, const SearchBuffer& buf, std::size_t itemsPerEntry) {
    if (buf.len < 4 || buf.len > kMaxOutputBytes || buf.data == nullptr) return nullptr;
    std::size_t pos = 0;
    std::uint32_t entryCount = 0;
    if (!readU32Le(buf.data, buf.len, pos, entryCount)) return nullptr;
    const std::size_t totalStrings = static_cast<std::size_t>(entryCount) * itemsPerEntry;
    if (totalStrings > static_cast<std::size_t>(kMaxInputUnits)) return nullptr;
    jclass stringClass = env->FindClass("java/lang/String");
    if (stringClass == nullptr || env->ExceptionCheck()) return nullptr;
    jobjectArray result = env->NewObjectArray(static_cast<jsize>(totalStrings), stringClass, nullptr);
    env->DeleteLocalRef(stringClass);
    if (result == nullptr || env->ExceptionCheck()) return nullptr;
    std::vector<jchar> scratch;
    for (std::size_t i = 0; i < totalStrings; ++i) {
        std::uint32_t unitLen = 0;
        if (!readU32Le(buf.data, buf.len, pos, unitLen)) {
            env->DeleteLocalRef(result);
            return nullptr;
        }
        const std::size_t byteLen = static_cast<std::size_t>(unitLen) * 2;
        if (buf.len - pos < byteLen) {
            env->DeleteLocalRef(result);
            return nullptr;
        }
        jstring item = decodeUtf16LeString(env, buf.data + pos, unitLen, scratch);
        pos += byteLen;
        if (item == nullptr || env->ExceptionCheck()) {
            env->DeleteLocalRef(result);
            return nullptr;
        }
        env->SetObjectArrayElement(result, static_cast<jsize>(i), item);
        env->DeleteLocalRef(item);
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(result);
            return nullptr;
        }
    }
    if (pos != buf.len) {
        env->DeleteLocalRef(result);
        return nullptr;
    }
    return result;
}
}  // namespace

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_suixing_agent_mcp_NativeMcpOpsJni_nativeSplitCommand(
        JNIEnv* env, jobject, jstring line) {
    try {
        jchar stack[512];
        std::vector<jchar> heap;
        const std::uint16_t* ptr = nullptr;
        std::size_t len = 0;
        if (!loadUtf16(env, line, stack, heap, ptr, len)) return nullptr;
        RustResponse response;
        if (sx_mcp_split_command(ptr, len, &response.value) != 0) return nullptr;
        return decodeStringArray(env, response.value, 1);
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_suixing_agent_mcp_NativeMcpOpsJni_nativeParseKvLines(
        JNIEnv* env, jobject, jstring text, jchar sep) {
    try {
        jchar stack[1024];
        std::vector<jchar> heap;
        const std::uint16_t* ptr = nullptr;
        std::size_t len = 0;
        if (!loadUtf16(env, text, stack, heap, ptr, len)) return nullptr;
        RustResponse response;
        if (sx_mcp_parse_kv_lines(ptr, len, static_cast<std::uint16_t>(sep), &response.value) != 0) {
            return nullptr;
        }
        return decodeStringArray(env, response.value, 2);
    } catch (...) {
        return nullptr;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_suixing_agent_mcp_NativeMcpOpsJni_nativeToolName(
        JNIEnv* env, jobject, jstring server, jstring tool) {
    try {
        jchar serverStack[256];
        jchar toolStack[256];
        std::vector<jchar> serverHeap;
        std::vector<jchar> toolHeap;
        const std::uint16_t* serverPtr = nullptr;
        const std::uint16_t* toolPtr = nullptr;
        std::size_t serverLen = 0;
        std::size_t toolLen = 0;
        if (!loadUtf16(env, server, serverStack, serverHeap, serverPtr, serverLen)) return nullptr;
        if (!loadUtf16(env, tool, toolStack, toolHeap, toolPtr, toolLen)) return nullptr;
        RustResponse response;
        if (sx_mcp_tool_name(serverPtr, serverLen, toolPtr, toolLen, &response.value) != 0) {
            return nullptr;
        }
        if (response.value.len % 2 != 0 || response.value.len > 256 ||
            (response.value.len > 0 && response.value.data == nullptr)) {
            return nullptr;
        }
        std::vector<jchar> scratch;
        return decodeUtf16LeString(env, response.value.data, response.value.len / 2, scratch);
    } catch (...) {
        return nullptr;
    }
}
