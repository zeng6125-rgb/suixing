package com.suixing.agent.llm

import com.suixing.agent.core.parseIpv4FirstTwoOctets
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/** No DNS lookup: names resembling private IPv4 addresses must never acquire TLS exceptions. */
internal fun isPrivateEndpointHost(host: String): Boolean {
    val h = host.trim().lowercase().removeSurrounding("[", "]")
    if (h == "localhost" || h.endsWith(".local") && h.length > 6) return true
    if (':' in h) {
        val address = runCatching { java.net.InetAddress.getByName(h) }.getOrNull() ?: return false
        return address.isLoopbackAddress || address.isLinkLocalAddress ||
            (address.address.size == 16 && (address.address[0].toInt() and 0xfe) == 0xfc)
    }
    val packed = parseIpv4FirstTwoOctets(h, maxDigitsPerOctet = Int.MAX_VALUE)
    if (packed < 0) return false
    val a = packed ushr 8
    val b = packed and 0xff
    return a == 127 || a == 10 ||
        a == 192 && b == 168 || a == 169 && b == 254 ||
        a == 172 && b in 16..31
}

/** Checked on every network exchange, including redirects; LAN/keyless endpoints remain usable. */
internal class EndpointPolicyException : IOException("公网接口携带凭据时必须使用 HTTPS，请修改接口地址")

internal class PublicCredentialGuard : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.scheme == "http" && !isPrivateEndpointHost(request.url.host) &&
            request.headers.any { (name, value) ->
                value.isNotBlank() && (name.equals("authorization", true) ||
                    name.equals("cookie", true) || name.contains("token", true) ||
                    name.contains("api-key", true) || name.contains("apikey", true))
            }) {
            throw EndpointPolicyException()
        }
        return chain.proceed(request)
    }
}
