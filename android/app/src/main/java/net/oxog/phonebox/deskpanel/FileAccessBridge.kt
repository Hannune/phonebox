package net.oxog.phonebox.deskpanel

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/** Reads only persisted SAF trees, or (with the outside-folder switch and OS permission) any file path, and
 *  sends replies with the existing paired AgentLink. */
class FileAccessBridge(private val context: Context, private val link: AgentLink) {
    private data class Item(val uri: Uri, val name: String, val size: Long, val mtime: Long, val mime: String)
    /** Five directory levels keep recursive requests bounded on large or cyclic providers. */
    private val maxDepth = 5
    /** At most 500 file rows are returned for one listing request. */
    private val maxItems = 500
    /** Fallback upper bound only used when the PC did not send its own [FileAccessProtocol.Request.maxBytes]
     *  (older PC agent build); current requests carry the PC's own configured limit instead. */
    private val maxFileBytes = 100L * 1024 * 1024
    private val columns = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
    )

    fun sendFolders() { post("/api/phone/files/up/folders", FileAccessPrefs.folderBody(context), "application/json") }

    fun handle(request: FileAccessProtocol.Request) {
        try {
            FileAccessPrefs.pruneLostPermissions(context)
            val folders = FileAccessPrefs.folders(context)
            when (request.op) {
                "list", "recent" -> {
                    if (folders.isEmpty()) { error(request.req, "no-folders"); return }
                    val selected = if (request.folder.isNullOrEmpty()) folders else folders.filter { it.uri == request.folder }
                    if (selected.isEmpty()) { error(request.req, "not-allowed"); return }
                    val items = ArrayList<Item>()
                    val recent = request.op == "recent"
                    val limit = if (recent) (request.count ?: 20).coerceIn(0, maxItems) else maxItems
                    for (folder in selected) {
                        if (!recent && items.size >= limit) break
                        val tree = Uri.parse(folder.uri)
                        visit(tree, DocumentsContract.getTreeDocumentId(tree), 0, items, recent, limit)
                    }
                    val chosen = if (recent) items.sortedByDescending { it.mtime } else items
                    val array = JSONArray()
                    chosen.forEach { array.put(JSONObject().put("path", it.uri.toString()).put("name", it.name)
                        .put("size", it.size).put("mtime", it.mtime).put("kind", FileAccessProtocol.kind(it.mime))) }
                    post("/api/phone/files/up/listing", JSONObject().put("req", request.req).put("items", array).toString().toByteArray(Charsets.UTF_8), "application/json")
                }
                "get" -> get(request, folders)
            }
        } catch (_: SecurityException) { error(request.req, "not-allowed") }
          catch (_: java.io.FileNotFoundException) { error(request.req, "not-found") }
          catch (_: Exception) { error(request.req, "read-failed") }
    }

    private fun visit(tree: Uri, parentId: String, depth: Int, out: MutableList<Item>, recent: Boolean, limit: Int) {
        if (depth > maxDepth || limit == 0 || (!recent && out.size >= limit)) return
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        context.contentResolver.query(children, columns, null, null, null)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val sizeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)
            val timeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            val mimeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext() && (recent || out.size < limit)) {
                val id = cursor.getString(idCol) ?: continue
                val mime = cursor.getString(mimeCol) ?: ""
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    if (depth < maxDepth) visit(tree, id, depth + 1, out, recent, limit)
                } else {
                    val item = Item(DocumentsContract.buildDocumentUriUsingTree(tree, id), cursor.getString(nameCol) ?: "",
                        if (cursor.isNull(sizeCol)) -1 else cursor.getLong(sizeCol),
                        if (cursor.isNull(timeCol)) 0 else cursor.getLong(timeCol), mime)
                    if (out.size < limit) out.add(item)
                    else if (recent) {
                        val oldest = out.indices.minByOrNull { out[it].mtime } ?: continue
                        if (item.mtime > out[oldest].mtime) out[oldest] = item
                    }
                }
            }
        } ?: throw java.io.IOException("query failed")
    }

    /** [FileAccessProtocol.allowed] decides whether a "get" path is inside a registered SAF folder or, otherwise,
     *  reached only through the outside-folder switch and OS permission; no other path outside those is ever served. */
    private fun get(request: FileAccessProtocol.Request, folders: List<FileAccessPrefs.Folder>) {
        val path = request.path ?: return error(request.req, "not-found")
        if (FileAccessProtocol.allowed(path, folders.map { it.uri })) getInside(request, Uri.parse(path))
        else getOutside(request, path)
    }

    private fun getInside(request: FileAccessProtocol.Request, uri: Uri) {
        val item = context.contentResolver.query(uri, columns, null, null, null)?.use { c ->
            if (!c.moveToFirst()) null else Item(uri,
                c.getString(c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)) ?: "",
                c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE).let { if (c.isNull(it)) -1 else c.getLong(it) },
                c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_LAST_MODIFIED).let { if (c.isNull(it)) 0 else c.getLong(it) },
                c.getString(c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)) ?: "")
        }
        if (item == null) { error(request.req, "not-found"); return }
        if (item.mime == DocumentsContract.Document.MIME_TYPE_DIR) { error(request.req, "not-found"); return }
        if (item.size < 0) { error(request.req, "read-failed"); return }
        val input = context.contentResolver.openInputStream(uri) ?: run { error(request.req, "not-found"); return }
        val mime = FileAccessProtocol.mimeOverride(item.name.substringAfterLast('.', "")) ?: item.mime
        sendFile(request, input, item.size, item.name, mime)
    }

    /** Only reached when [FileAccessProtocol.allowed] already found the path outside every registered SAF folder;
     *  the owner's switch and OS permission (checked again here, not just trusted from the PC's cached state) are
     *  the only things that let this read a path with ordinary [java.io.File] access instead of the SAF tree. */
    private fun getOutside(request: FileAccessProtocol.Request, path: String) {
        FileAccessProtocol.outsideDecision(FileAccessPrefs.outsideEnabled(context), FileAccessPrefs.hasOutsidePermission(context))
            ?.let { error(request.req, it); return }
        val file = try { File(path).canonicalFile } catch (_: Exception) { error(request.req, "not-found"); return }
        if (!file.isFile) { error(request.req, "not-found"); return }
        val size = file.length()
        val extension = file.extension.lowercase()
        val mime = FileAccessProtocol.mimeOverride(extension)
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
        sendFile(request, FileInputStream(file), size, file.name, mime)
    }

    private fun sendFile(request: FileAccessProtocol.Request, input: InputStream, size: Long, name: String, mime: String) {
        input.use { stream ->
            if (FileAccessProtocol.tooBig(size, request.maxBytes, maxFileBytes)) { error(request.req, "too-big"); return }
            if (!post("/api/phone/files/up/listing", FileAccessProtocol.mimeBody(request.req, mime).toByteArray(Charsets.UTF_8), "application/json")) {
                error(request.req, "read-failed")
                return
            }
            val buffer = ByteArray(request.chunk)
            val count = FileAccessProtocol.chunkCount(size, request.chunk)
            for (index in 0 until count) {
                val length = if (index == count - 1) FileAccessProtocol.lastChunkSize(size, request.chunk) else request.chunk
                var read = 0
                while (read < length) {
                    val got = stream.read(buffer, read, length - read)
                    if (got <= 0) throw java.io.IOException("short file")
                    read += got
                }
                val body = if (length == buffer.size) buffer else buffer.copyOf(length)
                if (!post(FileAccessProtocol.chunkPath(request.req, index, size, name, index == count - 1), body, "application/octet-stream")) {
                    error(request.req, "read-failed")
                    return
                }
            }
        }
    }

    private fun error(req: String, reason: String) {
        post("/api/phone/files/up/listing", JSONObject().put("req", req).put("error", reason).toString().toByteArray(Charsets.UTF_8), "application/json")
    }

    private fun post(path: String, body: ByteArray, type: String): Boolean = try {
        link.request("POST", path, body, type, 30_000).let { reply -> reply.body.use { reply.code in 200..299 } }
    } catch (_: Exception) { false }
}
