package net.oxog.phonebox.deskpanel

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

object FileAccessPrefs {
    data class Folder(val uri: String, val label: String, val root: String)
    private fun prefs(context: Context) = context.getSharedPreferences("fileaccess", Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = prefs(context).getBoolean("enabled", false)
    fun setEnabled(context: Context, on: Boolean) { prefs(context).edit().putBoolean("enabled", on).apply() }

    @Synchronized fun folders(context: Context): List<Folder> {
        val json = try { JSONArray(prefs(context).getString("folders", "[]")) } catch (_: Exception) { return emptyList() }
        return (0 until json.length()).mapNotNull { i ->
            val item = json.optJSONObject(i) ?: return@mapNotNull null
            val uri = item.optString("uri").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            Folder(uri, item.optString("label"), item.optString("root"))
        }.distinctBy { it.uri }
    }

    @Synchronized fun add(context: Context, folder: Folder) {
        if (folders(context).any { it.uri == folder.uri }) return
        save(context, folders(context) + folder)
    }

    @Synchronized fun remove(context: Context, uri: String) { save(context, folders(context).filterNot { it.uri == uri }) }

    @Synchronized fun pruneLostPermissions(context: Context): Boolean {
        val granted = context.contentResolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri.toString() }.toSet()
        val before = folders(context)
        val after = before.filter { it.uri in granted }
        if (after.size == before.size) return false
        save(context, after)
        return true
    }

    fun state(context: Context): String = JSONObject().put("enabled", enabled(context)).put("folders", folderArray(folders(context))).toString()
    fun folderBody(context: Context): ByteArray = JSONObject().put("folders", folderArray(folders(context))).toString().toByteArray(Charsets.UTF_8)

    private fun folderArray(folders: List<Folder>): JSONArray = JSONArray().apply {
        folders.forEach { put(JSONObject().put("uri", it.uri).put("label", it.label).put("root", it.root)) }
    }

    private fun save(context: Context, folders: List<Folder>) {
        prefs(context).edit().putString("folders", folderArray(folders).toString()).apply()
    }
}
