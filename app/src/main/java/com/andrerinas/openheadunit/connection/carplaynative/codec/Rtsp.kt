package com.andrerinas.openheadunit.connection.carplaynative.codec

/**
 * RTSP request parsing and response building for the AirPlay control channel.
 * Ported from LIVI (https://github.com/f-io/LIVI), crate livi-cp, `rtsp.rs`.
 */
object Rtsp {
    /** A larger body is refused before any buffer grows to hold it. */
    const val MAX_BODY = 1 shl 20

    /** A header section longer than this, ended or not, is refused. */
    const val MAX_HEADER = 1 shl 16

    /** [headers] has lower-case names. */
    class Request(
        val method: String,
        val path: String,
        val protocol: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    class Response(
        val status: Int = 200,
        val headers: List<Pair<String, String>> = emptyList(),
        val body: ByteArray = ByteArray(0),
        val protocol: String? = null,
        val statusText: String? = null,
    )

    sealed class Parsed {
        /** The whole requests at the front of the buffer, and the partial rest to keep. */
        class Ok(val requests: List<Request>, val rest: ByteArray) : Parsed()
        object TooLarge : Parsed()
        object Invalid : Parsed()
    }

    private val HEADER_END = "\r\n\r\n".toByteArray(Charsets.US_ASCII)

    fun parse(buf: ByteArray): Parsed {
        val requests = ArrayList<Request>()
        var offset = 0
        while (offset < buf.size) {
            val headEnd = find(buf, HEADER_END, offset)
            if ((if (headEnd < 0) buf.size else headEnd) - offset > MAX_HEADER) return Parsed.TooLarge
            if (headEnd < 0) break
            val head = String(CharArray(headEnd - offset) { (buf[offset + it].toInt() and 0x7f).toChar() })
            val lines = head.split("\r\n")
            val requestLine = lines[0].split(' ')
            if (requestLine[0].isEmpty()) return Parsed.Invalid
            val headers = HashMap<String, String>()
            var parsedContentLength: Int? = null
            var hasContentLength = false
            for (line in lines.drop(1)) {
                val colon = line.indexOf(':')
                if (colon >= 0) {
                    val name = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    if (name == "content-length") {
                        val len = parseContentLengthStrict(value)
                        if (len == CONTENT_LENGTH_TOO_LARGE) return Parsed.TooLarge
                        if (len < 0) return Parsed.Invalid
                        if (hasContentLength && parsedContentLength != len) return Parsed.Invalid
                        hasContentLength = true
                        parsedContentLength = len
                    }
                    headers[name] = value
                }
            }
            val length = parsedContentLength ?: 0
            val bodyStart = headEnd + HEADER_END.size
            val bodyEnd = bodyStart + length
            if (bodyEnd > buf.size) break
            requests.add(
                Request(
                    method = requestLine[0],
                    path = requestLine.getOrElse(1) { "" },
                    protocol = requestLine.getOrElse(2) { "RTSP/1.0" },
                    headers = headers,
                    body = buf.copyOfRange(bodyStart, bodyEnd),
                ),
            )
            offset = bodyEnd
        }
        return Parsed.Ok(requests, buf.copyOfRange(offset, buf.size))
    }

    /** Echoes the request CSeq and sets Content-Length to the body size. */
    fun buildResponse(request: Request, response: Response): ByteArray {
        val protocol = response.protocol ?: request.protocol
        val text = response.statusText ?: statusText(response.status)
        val headers = ArrayList(response.headers)
        fun set(name: String, value: String) {
            val at = headers.indexOfFirst { it.first == name }
            if (at >= 0) headers[at] = name to value else headers.add(name to value)
        }
        request.headers["cseq"]?.let { set("CSeq", it) }
        set("Content-Length", response.body.size.toString())
        val head = buildString {
            append(protocol).append(' ').append(response.status).append(' ').append(text).append("\r\n")
            for ((name, value) in headers) append(name).append(": ").append(value).append("\r\n")
            append("\r\n")
        }
        return head.toByteArray(Charsets.US_ASCII) + response.body
    }

    private const val CONTENT_LENGTH_INVALID = -1
    private const val CONTENT_LENGTH_TOO_LARGE = -2

    /** Strict canonical non-negative ASCII decimal length; returns [CONTENT_LENGTH_INVALID] or [CONTENT_LENGTH_TOO_LARGE]. */
    private fun parseContentLengthStrict(value: String): Int {
        if (value.isEmpty() || !value.all { it in '0'..'9' }) return CONTENT_LENGTH_INVALID
        val n = value.toBigIntegerOrNull() ?: return CONTENT_LENGTH_INVALID
        return if (n.compareTo(java.math.BigInteger.valueOf(MAX_BODY.toLong())) > 0) CONTENT_LENGTH_TOO_LARGE else n.toInt()
    }

    /** Null when invalid or over [MAX_BODY]. Absent header (`null`) means 0 bytes. */
    internal fun contentLength(value: String?): Int? {
        if (value == null) return 0
        val parsed = parseContentLengthStrict(value.trim())
        return if (parsed < 0) null else parsed
    }

    private fun statusText(status: Int): String = when (status) {
        400 -> "Bad Request"
        404 -> "Not Found"
        470 -> "Connection Authorization Required"
        500 -> "Internal Server Error"
        else -> "OK"
    }

    private fun find(haystack: ByteArray, needle: ByteArray, start: Int): Int {
        for (i in start..haystack.size - needle.size) {
            var j = 0
            while (j < needle.size && haystack[i + j] == needle[j]) j++
            if (j == needle.size) return i
        }
        return -1
    }
}
