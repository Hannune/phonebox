package net.oxog.phonebox.deskpanel

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject

object FileAccessPrefs {
    data class Folder(val uri: String, val label: String, val root: String)
    private fun prefs(context: Context) = context.getSharedPreferences("fileaccess", Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = prefs(context).getBoolean("enabled", false)
    fun setEnabled(context: Context, on: Boolean) { prefs(context).edit().putBoolean("enabled", on).apply() }

    /** The "allow files outside the selected folders, with my permission each time" switch. Off by default. */
    fun outsideEnabled(context: Context): Boolean = prefs(context).getBoolean("outsideFolders", false)
    fun setOutsideEnabled(context: Context, on: Boolean) { prefs(context).edit().putBoolean("outsideFolders", on).apply() }

    /** Whether the OS currently grants the broad access that outside-folder requests need. */
    fun hasOutsidePermission(context: Context): Boolean = when {
        Build.VERSION.SDK_INT >= 30 -> Environment.isExternalStorageManager()
        // checkSelfPermission needs API 23; below that, dangerous permissions are granted at install time.
        Build.VERSION.SDK_INT >= 23 -> context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        else -> true
    }

    /** True, and remembers the new value, only the first time [hasOutsidePermission] differs from the last check
     *  (e.g. after returning from the system settings screen); lets the caller push state just on real changes. */
    @Synchronized fun outsidePermissionChanged(context: Context): Boolean {
        val now = hasOutsidePermission(context)
        val key = "lastOutsidePermission"
        if (prefs(context).getBoolean(key, false) == now) return false
        prefs(context).edit().putBoolean(key, now).apply()
        return true
    }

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

    fun state(context: Context): String = JSONObject().put("enabled", enabled(context))
        .put("outsideEnabled", outsideEnabled(context)).put("outsidePermission", hasOutsidePermission(context))
        .put("folders", folderArray(folders(context))).toString()

    /** Sent to the paired computer on every folder, switch or outside-permission change, even while [enabled] is off,
     *  so it always knows the phone's current state instead of guessing from a stale cache. */
    fun folderBody(context: Context): ByteArray = JSONObject().put("enabled", enabled(context))
        .put("outsideEnabled", outsideEnabled(context)).put("outsidePermission", hasOutsidePermission(context))
        .put("folders", folderArray(folders(context))).toString().toByteArray(Charsets.UTF_8)

    private fun folderArray(folders: List<Folder>): JSONArray = JSONArray().apply {
        folders.forEach { put(JSONObject().put("uri", it.uri).put("label", it.label).put("root", it.root)) }
    }

    private fun save(context: Context, folders: List<Folder>) {
        prefs(context).edit().putString("folders", folderArray(folders).toString()).apply()
    }
}
