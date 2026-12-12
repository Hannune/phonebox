package net.oxog.phonebox.deskpanel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.util.concurrent.Executors

/** Keeps the phone-files SSE subscription alive while the owner's switch is on. */
class FileAccessService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor() // every request waits behind the previous request
    private var stream: AgentStream? = null
    private var link: AgentLink? = null
    private var wanted = false
    private var activePc: String? = null
    @Volatile private var generation = 0
    private val pairingChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        main.post { if (wanted && FileAccessPrefs.enabled(this)) restartStream() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSharedPreferences(AgentLink.PAIRING_PREFS, Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(pairingChanged)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try { goForeground() } catch (_: Exception) { stopSelf(); return START_NOT_STICKY }
        if (!FileAccessPrefs.enabled(this)) { stopSelf(); return START_NOT_STICKY }
        FileAccessPrefs.pruneLostPermissions(this)
        if (stream == null) restartStream()
        else if (intent?.action == ACTION_FOLDERS) sendFolders()
        return START_STICKY
    }

    private fun restartStream() {
        stopStream()
        wanted = true
        val mine = ++generation
        val app = applicationContext
        worker.execute {
            val fresh = try { AgentLink(app) } catch (_: Exception) { return@execute }
            val active = app.getSharedPreferences(AgentLink.PAIRING_PREFS, Context.MODE_PRIVATE).getString("active", null)
            main.post {
                if (mine != generation || !wanted) closeLater(fresh) else startStream(mine, fresh, active)
            }
        }
    }

    private fun startStream(mine: Int, fresh: AgentLink, active: String?) {
        if (active != activePc) eventIds.clear()
        activePc = active
        link = fresh
        sendFolders()
        stream = AgentStream(fresh, "/api/bridge/stream", readTimeoutMs = 40_000,
            retryMinMs = 2_000, retryMaxMs = 60_000, refusedRetryMs = 60_000,
            rotateOnWifi = false, eventIds = eventIds) { event, data ->
            if (mine != generation || event != "phone-files") return@AgentStream
            val request = FileAccessProtocol.parseEvent(data) ?: return@AgentStream
            worker.execute {
                if (mine == generation && FileAccessPrefs.enabled(applicationContext)) FileAccessBridge(applicationContext, fresh).handle(request)
            }
        }.also { it.start() }
    }

    private fun sendFolders() {
        val current = link ?: return
        val mine = generation
        worker.execute { if (mine == generation) FileAccessBridge(applicationContext, current).sendFolders() }
    }

    private fun stopStream() {
        stream?.stop(); stream = null
        link?.let { closeLater(it) }; link = null
    }

    private fun closeLater(old: AgentLink) { worker.execute { try { old.close() } catch (_: Exception) {} } }

    private fun goForeground() {
        val note = notification()
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NOTIFICATION_ID, note)
    }

    private fun notification(): Notification {
        val immutable = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        val open = PendingIntent.getActivity(this, 2, Intent(this, BridgeActivity::class.java), immutable or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Phone files", NotificationManager.IMPORTANCE_LOW))
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setPriority(Notification.PRIORITY_MIN)
        }
        return builder.setSmallIcon(R.drawable.ic_tile).setContentTitle("Phone file access")
            .setContentText("Sharing selected folders with the paired computer")
            .setContentIntent(open).setOngoing(true).build()
    }

    override fun onDestroy() {
        getSharedPreferences(AgentLink.PAIRING_PREFS, Context.MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(pairingChanged)
        generation++; wanted = false
        stopStream(); eventIds.clear()
        worker.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "phone-files"
        private const val NOTIFICATION_ID = 8
        private const val ACTION_FOLDERS = "net.oxog.phonebox.deskpanel.FILE_ACCESS_FOLDERS"
        private val eventIds = AgentStream.EventIds()

        fun sync(context: Context) {
            val app = context.applicationContext
            val intent = Intent(app, FileAccessService::class.java)
            if (!FileAccessPrefs.enabled(app)) { app.stopService(intent); return }
            try {
                if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(intent) else app.startService(intent)
            } catch (_: Exception) {}
        }

        /** A folder change is sent even when the file access switch is off. */
        fun foldersChanged(context: Context) {
            val app = context.applicationContext
            if (FileAccessPrefs.enabled(app)) {
                val intent = Intent(app, FileAccessService::class.java).setAction(ACTION_FOLDERS)
                try { if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(intent) else app.startService(intent) } catch (_: Exception) {}
            } else {
                Thread({
                    val link = try { AgentLink(app) } catch (_: Exception) { return@Thread }
                    try { FileAccessBridge(app, link).sendFolders() } finally { link.close() }
                }, "phone-files-folders").start()
            }
        }
    }
}
