package io.saipocket.core

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Turns what the user typed into the base address of an OpenAI-compatible API.
 *
 *   192.168.1.5             -> http://192.168.1.5:1234/v1   (LM Studio's port)
 *   192.168.1.5:8080        -> http://192.168.1.5:8080/v1
 *   claw                    -> http://claw:1234/v1
 *   llm.example.com         -> https://llm.example.com/v1   (a public name, e.g. a Cloudflare tunnel)
 *   https://host/custom/v1/ -> https://host/custom/v1
 */
object ServerUrl {
    const val DEFAULT_PORT = 1234
    private val LOCAL_SUFFIXES = listOf(".local", ".lan", ".home", ".internal", ".localhost", ".box")
    private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")
    private val PORT = Regex(""":(\d+)$""")

    /** Throws IllegalArgumentException with a readable reason if the address cannot be used. */
    fun normalize(raw: String): String {
        val text = raw.trim()
        require(text.isNotEmpty()) { "Empty address" }
        val hasScheme = "://" in text
        if (hasScheme) {
            val scheme = text.substringBefore("://").lowercase()
            require(scheme == "http" || scheme == "https") { "Only http and https are supported" }
        }
        val full = if (hasScheme) text else guessScheme(text) + "://" + text
        val url = full.toHttpUrlOrNull() ?: throw IllegalArgumentException("Cannot read this address")
        require(url.username.isEmpty() && url.password.isEmpty()) { "Put the key into the API key field, not the address" }

        val builder = HttpUrl.Builder().scheme(url.scheme).host(url.host).port(url.port)
        if (!hasScheme && url.scheme == "http" && explicitPort(text) == null) builder.port(DEFAULT_PORT)
        var path = url.encodedPath.trimEnd('/')
        path = path.removeSuffix("/chat/completions").removeSuffix("/models").trimEnd('/')
        builder.encodedPath(path.ifEmpty { "/v1" })
        return builder.build().toString().trimEnd('/')
    }

    /** The address of an ordinary web service such as SearXNG: no default port, no /v1. */
    fun site(raw: String): String {
        val text = raw.trim()
        require(text.isNotEmpty()) { "Empty address" }
        val full = if ("://" in text) text else guessScheme(text) + "://" + text
        val url = full.toHttpUrlOrNull() ?: throw IllegalArgumentException("Cannot read this address")
        require(url.username.isEmpty() && url.password.isEmpty()) { "Addresses with a login are not supported" }
        return url.newBuilder().query(null).fragment(null).build().toString().trimEnd('/').removeSuffix("/search").trimEnd('/')
    }

    /** True when an API key would cross the internet unencrypted: plain http to an address outside the home network. */
    fun exposesKey(baseUrl: String): Boolean {
        val url = baseUrl.toHttpUrlOrNull() ?: return false
        return url.scheme == "http" && !isLocalHost(url.host)
    }

    private fun authority(text: String) = text.substringBefore('/').substringBefore('?')

    private fun explicitPort(text: String): Int? {
        val a = authority(text)
        if (a.startsWith("[") && a.endsWith("]")) return null
        return PORT.find(a)?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun guessScheme(text: String): String {
        val port = explicitPort(text)
        if (port == 443) return "https"
        if (port != null) return "http"
        val host = authority(text).lowercase()
        return if (IPV4.matches(host) || isLocalHost(host)) "http" else "https"
    }

    private fun isLocalHost(hostRaw: String): Boolean {
        val host = hostRaw.lowercase().trim('[', ']')
        if (host == "localhost" || LOCAL_SUFFIXES.any { host.endsWith(it) }) return true
        if (IPV4.matches(host)) {
            val p = host.split('.').map { it.toInt() }
            return p[0] == 10 || p[0] == 127 || (p[0] == 192 && p[1] == 168) || (p[0] == 172 && p[1] in 16..31) ||
                (p[0] == 169 && p[1] == 254) || (p[0] == 100 && p[1] in 64..127) // the last one: Tailscale / CGNAT
        }
        if (':' in host) return host == "::1" || host.startsWith("fe80") || host.startsWith("fc") || host.startsWith("fd")
        return '.' !in host
    }
}
