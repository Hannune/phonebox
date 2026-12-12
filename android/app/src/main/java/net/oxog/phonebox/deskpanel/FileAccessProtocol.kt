package net.oxog.phonebox.deskpanel

import java.net.URLEncoder

/** Wire rules that can be checked by local JVM tests without Android. */
object FileAccessProtocol {
    data class Request(val req: String, val op: String, val folder: String?, val path: String?, val count: Int?, val chunk: Int, val maxBytes: Long?)
    const val DEFAULT_CHUNK = 1_048_576
    const val MAX_CHUNK = 1_048_576

    fun parseEvent(data: String): Request? {
        val values = BridgeClip.parseObject(data) ?: return null
        val text = values["text"] as? String
        return if (text != null) parseRequest(text) else if (values.containsKey("req")) parseRequest(data) else null
    }

    fun mimeBody(req: String, mime: String?): String =
        "{\"req\":${jsonString(req)},\"mime\":${jsonString(mime?.takeIf { it.isNotBlank() } ?: "application/octet-stream")}}"

    private fun jsonString(value: String): String = buildString {
        append('"')
        for (c in value) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u").append(c.code.toString(16).padStart(4, '0')) else append(c)
        }
        append('"')
    }

    fun parseRequest(json: String): Request? {
        val values = BridgeClip.parseObject(json) ?: return null
        val req = (values["req"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        val op = values["op"] as? String ?: return null
        if (op !in setOf("list", "recent", "get")) return null
        val folder = values["folder"] as? String
        val path = values["path"] as? String
        if (op == "get" && path.isNullOrBlank()) return null
        val count = (values["count"] as? Number)?.toInt()
        val chunk = (values["chunk"] as? Number)?.toInt() ?: DEFAULT_CHUNK
        if (chunk < 1 || chunk > MAX_CHUNK) return null
        val maxBytes = (values["maxBytes"] as? Number)?.toLong()
        return Request(req, op, folder, path, count, chunk, maxBytes)
    }

    /** Extensions Android's own tables get wrong or skip (`m4a` reported as `audio/mpeg` by some SAF providers,
     *  `audio/mp4`/`video/mp4` missing from older system tables): checked ahead of both the system MimeTypeMap and
     *  whatever a provider reported, for a path inside or outside a registered folder alike. Null for an extension
     *  not listed here, so the caller's own answer (provider or system table) stands unchanged. */
    private val mimeOverrides = mapOf(
        "m4a" to "audio/mp4", "m4b" to "audio/mp4",
        "aac" to "audio/aac", "opus" to "audio/opus",
        "mp4" to "video/mp4", "m4v" to "video/mp4",
    )

    fun mimeOverride(extension: String): String? = mimeOverrides[extension.lowercase()]

    fun kind(mime: String?): String = when {
        mime == null -> "other"
        mime.startsWith("text/", true) || mime.equals("application/json", true) || mime.equals("application/xml", true) ||
            mime.equals("text/csv", true) || mime.equals("application/csv", true) || mime.endsWith("+json", true) || mime.endsWith("+xml", true) -> "text"
        mime.startsWith("image/", true) -> "image"
        mime.startsWith("audio/", true) -> "audio"
        mime.startsWith("video/", true) -> "video"
        else -> "other"
    }

    fun allowed(path: String, folders: Collection<String>): Boolean = folders.any { it.isNotEmpty() && path.startsWith(it) }

    /** The reason to refuse a "get" path already found outside every registered folder, or null to go ahead and
     *  read it; kept Android-free so the owner-switch/permission precedence is checked by a plain JVM test. */
    fun outsideDecision(outsideEnabled: Boolean, hasOutsidePermission: Boolean): String? = when {
        !outsideEnabled -> "outside-disabled"
        !hasOutsidePermission -> "outside-no-permission"
        else -> null
    }

    /** The PC's own [Request.maxBytes] wins when it sent one; [fallback] only covers an older PC build that never did. */
    fun tooBig(size: Long, requestMaxBytes: Long?, fallback: Long): Boolean = size > (requestMaxBytes ?: fallback)

    fun chunkCount(total: Long, chunk: Int): Long {
        require(total >= 0 && chunk > 0)
        return if (total == 0L) 1 else 1 + (total - 1) / chunk
    }

    fun lastChunkSize(total: Long, chunk: Int): Int {
        require(total >= 0 && chunk > 0)
        return if (total == 0L) 0 else (total - (chunkCount(total, chunk) - 1) * chunk).toInt()
    }

    fun chunkPath(req: String, index: Long, total: Long, name: String, last: Boolean): String =
        "/api/phone/files/up/chunk?req=${encode(req)}&index=$index&total=$total&name=${encode(name)}&last=${if (last) 1 else 0}"

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")
}
