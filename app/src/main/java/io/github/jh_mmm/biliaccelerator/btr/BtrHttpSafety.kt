package io.github.jh_mmm.biliaccelerator.btr

import io.github.jh_mmm.biliaccelerator.core.BiliAcceleratorCore
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.ResponseBody
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress

internal data class ParsedContentRange(
    val start: Long,
    val end: Long,
    val total: Long?
)

internal data class BoundedHttpRequest(
    val method: String,
    val path: String,
    val headers: Map<String, String>
)

internal class HttpRequestTooLargeException(message: String) : Exception(message)

internal object BtrHttpSafety {
    const val MAX_UPSTREAM_BODY_BYTES = 2 * 1024 * 1024
    private val nativePlatforms = setOf("android", "ios", "iphone", "ipad", "tv", "ott")

    fun isNativeAppUrl(url: HttpUrl): Boolean {
        val platform = url.queryParameter("platform")?.trim()?.lowercase() ?: return false
        return platform in nativePlatforms || platform.startsWith("android_")
    }

    fun validatedPlayerReferer(value: String?): String? {
        if (value == null || value.length > 2048 || value.any { it !in '!'..'~' }) return null
        val url = value.toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        val host = url.host
        if (host != "bilibili.com" && !host.endsWith(".bilibili.com") &&
            host != "bilibili.tv" && !host.endsWith(".bilibili.tv")
        ) return null
        return url.newBuilder().query(null).fragment(null).build().toString()
    }
    private val CONTENT_RANGE_REGEX = Regex("""^bytes\s+(\d+)-(\d+)/(\d+|\*)$""", RegexOption.IGNORE_CASE)
    private val IPV4_LITERAL = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")

    /**
     * Every BTR upstream request must be an HTTPS URL on an official
     * Bilibili media/CDN domain. Public custom hosts, HTTP URLs and literal
     * private addresses are intentionally not accepted for proxying.
     */
    fun upstreamRejectionReason(raw: String): String? {
        val url = raw.toHttpUrlOrNull() ?: return "invalid URL"
        if (url.scheme != "https") return "scheme must be https"
        if (url.port != 443) return "upstream port must be 443"
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return "embedded credentials are not allowed"
        val host = url.host.trim()
        if (host.isEmpty()) return "empty host"
        if (!BiliAcceleratorCore.isOfficialBiliHost(host)) return "host $host is not an official Bilibili CDN"

        val literal = host.removePrefix("[").removeSuffix("]")
        if (IPV4_LITERAL.matches(literal) || literal.contains(':')) {
            val address = runCatching { InetAddress.getByName(literal) }.getOrNull()
                ?: return "invalid literal address $host"
            if (!PublicAddressPolicy.isPublicAddress(address)) {
                return "literal host $host is not public"
            }
        }
        return null
    }

    fun isAllowedUpstreamUrl(raw: String): Boolean {
        return upstreamRejectionReason(raw) == null
    }

    /**
     * Read at most [maxBytes]. Returning null means the peer attempted to send
     * more than the caller declared safe; callers should fail over rather than
     * allocating an unbounded byte array.
     */
    fun readBodyLimited(body: ResponseBody?, maxBytes: Int): ByteArray? {
        if (body == null) return ByteArray(0)
        if (maxBytes < 0 || maxBytes > MAX_UPSTREAM_BODY_BYTES) return null

        val declared = body.contentLength()
        if (declared > maxBytes) return null
        val bytes = ByteArray(maxBytes)
        return body.byteStream().use { input ->
            var offset = 0
            while (offset < maxBytes) {
                val read = input.read(bytes, offset, maxBytes - offset)
                if (read < 0) return@use bytes.copyOf(offset)
                offset += read
            }
            if (input.read() < 0) bytes else null
        }
    }

    fun parseContentRange(value: String?): ParsedContentRange? {
        val match = value?.trim()?.let { CONTENT_RANGE_REGEX.matchEntire(it) } ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val totalField = match.groupValues[3]
        val total = if (totalField == "*") null else totalField.toLongOrNull() ?: return null
        if (start < 0 || end < start) return null
        if (total != null && (total <= end || total <= 0L)) return null
        return ParsedContentRange(start = start, end = end, total = total)
    }

    fun parseUnsatisfiedLength(value: String?): Long? =
        value?.trim()?.takeIf { it.startsWith("bytes */", ignoreCase = true) }
            ?.substring(8)?.takeIf { it.isNotEmpty() && it.all { digit -> digit in '0'..'9' } }
            ?.toLongOrNull()
}

/**
 * Bounded HTTP/1.x request parser for the loopback proxy.
 *
 * java.io.BufferedReader.readLine() has no size cap; a local process
 * could otherwise force the Bilibili process to allocate arbitrarily large
 * header strings. This parser rejects oversized requests before reading them
 * into memory.
 */
internal object BoundedHttpRequestParser {
    const val MAX_REQUEST_LINE_BYTES = 8 * 1024
    const val MAX_HEADER_LINE_BYTES = 8 * 1024
    const val MAX_TOTAL_HEADER_BYTES = 32 * 1024
    const val MAX_HEADERS = 64

    fun parse(input: InputStream): BoundedHttpRequest? {
        val buffered = if (input is BufferedInputStream) input else BufferedInputStream(input)
        val requestLine = readLineLimited(buffered, MAX_REQUEST_LINE_BYTES) ?: return null
        var totalHeaderBytes = requestLine.length + 2
        if (totalHeaderBytes > MAX_TOTAL_HEADER_BYTES) {
            throw HttpRequestTooLargeException("Request line exceeds header limit")
        }

        val parts = requestLine.split(' ', limit = 3)
        if (parts.size != 3 || (parts[2] != "HTTP/1.0" && parts[2] != "HTTP/1.1")) {
            throw IllegalArgumentException("Malformed request line")
        }
        val method = parts[0].uppercase()
        if (method != "GET" && method != "HEAD") {
            throw IllegalArgumentException("Unsupported method: $method")
        }
        val path = parts[1]
        if (!path.startsWith('/')) throw IllegalArgumentException("Invalid request path")

        val headers = LinkedHashMap<String, String>()
        var headerCount = 0
        while (true) {
            val line = readLineLimited(buffered, MAX_HEADER_LINE_BYTES)
                ?: throw IllegalArgumentException("Unexpected EOF in headers")
            totalHeaderBytes += line.length + 2
            if (totalHeaderBytes > MAX_TOTAL_HEADER_BYTES) {
                throw HttpRequestTooLargeException("Headers exceed total limit")
            }
            if (line.isEmpty()) break
            if (++headerCount > MAX_HEADERS) {
                throw HttpRequestTooLargeException("Too many headers")
            }

            val colon = line.indexOf(':')
            if (colon <= 0) throw IllegalArgumentException("Malformed header")
            val name = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim()
            if (!isValidHeaderName(name)) {
                throw IllegalArgumentException("Invalid header")
            }
            if (value.any { it != '\t' && it.isISOControl() }) {
                throw IllegalArgumentException("Control character in header")
            }
            if (name == "range" && name in headers) {
                throw IllegalArgumentException("Duplicate Range header")
            }
            headers[name] = value
        }

        return BoundedHttpRequest(method = method, path = path, headers = headers)
    }

    private fun readLineLimited(input: InputStream, maxBytes: Int): String? {
        val output = ByteArrayOutputStream(minOf(maxBytes, 256))
        while (true) {
            val value = input.read()
            if (value == -1) {
                if (output.size() == 0) return null
                throw IllegalArgumentException("Unexpected EOF in HTTP line")
            }
            if (value == '\n'.code) break
            if (value == '\r'.code) {
                if (input.read() != '\n'.code) throw IllegalArgumentException("Invalid HTTP line ending")
                break
            }
            if (output.size() >= maxBytes) {
                throw HttpRequestTooLargeException("HTTP line exceeds $maxBytes bytes")
            }
            output.write(value)
        }
        return String(output.toByteArray(), Charsets.US_ASCII)
    }

    private fun isValidHeaderName(value: String): Boolean {
        if (value.isEmpty()) return false
        return value.all { it.isLetterOrDigit() || it in "!#$%&'*+-.^_`|~" }
    }
}
