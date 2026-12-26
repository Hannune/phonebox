package net.oxog.phonebox.deskpanel

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Typed chat's file attachments: reads a picked/captured file's bytes and uploads them to the paired computer —
 *  POST /api/phone/files/up/chat (ChatAttachmentsApi.cs), gated the same as every other phone-files endpoint.
 *  One whole-file POST per attachment via [AgentLink.request]'s ByteArray body, unlike [FileAccessBridge]'s
 *  per-chunk push: that protocol exists for the PC pulling a file it chose; here the phone itself starts the
 *  send, so there is no PC-side request id to carry chunks against. */
object ChatAttachmentBridge {
    const val MAX_BYTES = 100L * 1024 * 1024

    data class Resolved(val name: String, val size: Long)
    data class UploadResult(val ok: Boolean, val id: String?, val name: String?, val size: Long, val error: String?)

    /** The display name and size SAF/the media provider reports for [uri], before anything is read. Size is -1
     *  when the provider does not say (read anyway, capped by [readCapped]). */
    fun resolve(context: Context, uri: Uri): Resolved {
        var name: String? = null
        var size = -1L
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) name = c.getString(nameIdx)
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) size = c.getLong(sizeIdx)
                }
            }
        } catch (_: Exception) {}
        return Resolved(name?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment ?: "file", size)
    }

    fun readCapped(context: Context, uri: Uri): ByteArray? {
        val input = try { context.contentResolver.openInputStream(uri) } catch (_: Exception) { null } ?: return null
        return input.use { readCapped(it) }
    }

    /** Reads at most [MAX_BYTES] + 1 bytes, so an unknown-size stream that turns out too big is caught without
     *  first buffering the whole thing: the one extra byte alone proves "too big" even without the true size. */
    fun readCapped(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > MAX_BYTES) return null
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    /** Uploads already-read bytes over [link]; null id/name and a non-null error on any failure, including the
     *  server's own re-check of the size. */
    fun upload(link: AgentLink, name: String, bytes: ByteArray): UploadResult = try {
        val reply = link.request("POST", "/api/phone/files/up/chat?name=" + Uri.encode(name), bytes,
            "application/octet-stream", 120_000)
        reply.body.use { body ->
            val text = body.readBytes().toString(Charsets.UTF_8)
            val json = try { org.json.JSONObject(text) } catch (_: Exception) { null }
            if (reply.code !in 200..299 || json == null || !json.optBoolean("ok", false))
                UploadResult(false, null, null, 0, json?.optString("error")?.takeIf { it.isNotBlank() } ?: "relay_unreachable")
            else UploadResult(true, json.optString("id"), json.optString("name", name), json.optLong("size", bytes.size.toLong()), null)
        }
    } catch (_: Exception) { UploadResult(false, null, null, 0, "failed") }
}
