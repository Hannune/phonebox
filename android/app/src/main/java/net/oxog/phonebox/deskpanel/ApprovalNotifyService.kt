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
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Keeps one connection to the agent's /api/stream alive so AI coding agent permission prompts reach this phone even
 * while PhoneBox itself is closed (ApprovalStore.AskAsync on the PC only offers a card to a phone it has heard from
 * in the last few seconds). /api/bridge/stream is a different, narrower endpoint gated by the Mac clipboard/file
 * bridge switches (403/501 when both are off) and must not be used here. On the stream's "approval"/"approval-done"
 * event, or every time it (re)connects at all ("open" — including after the phone was offline or this service's own
 * process died), fetches the pending list and reconciles the notification tray against it (see [reconcileWithServer]):
 * with Settings › General › AI coding agent permission prompts › "Notify on the phone … while PhoneBox is closed" on,
 * posts a high-importance notification (sound and vibration, no Allow/Deny action of its own) for every open card not
 * already shown; tapping it opens the app, where the pending card shows as usual, second tap for a high-risk one
 * included. Cancels any notification for a card no longer open, whichever way it reached that: "approval-done", a
 * reconcile after reconnecting, or [answered] called the moment the app itself got an answer accepted.
 */
class ApprovalNotifyService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var stream: AgentStream? = null
    private var link: AgentLink? = null
    private var wanted = false
    @Volatile private var generation = 0
    // a fresh install's AgentLink loads an empty pairing list once in its constructor and never re-reads it: without
    // this, a stream started before pairing finished would retry forever with that same, permanently-unpaired link.
    private val pairingChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> main.post { if (wanted) restartStream() } }
    // VPN/Wi-Fi dropping and coming back (2026-12-25, approvals must still work once the connection is back) must not leave the
    // stream waiting out a backoff of up to a minute: the moment any network becomes available, nudge() interrupts
    // whatever wait is in progress so the next attempt happens now. onAvailable also fires once at registration if
    // a network is already up, which is harmless (nudge() on a connection that is open rather than sleeping is a
    // no-op there — the interrupt either lands between attempts or is absorbed into one more failed attempt).
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { stream?.nudge() }
    }
    private var connectivityManager: ConnectivityManager? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSharedPreferences(AgentLink.PAIRING_PREFS, Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(pairingChanged)
        try {
            val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            connectivityManager = manager
            manager.registerNetworkCallback(NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), networkCallback)
        } catch (_: Exception) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try { goForeground() } catch (_: Exception) { stopSelf(); return START_NOT_STICKY }
        if (stream == null) restartStream()
        return START_STICKY
    }

    private fun restartStream() {
        stopStream()
        wanted = true
        val mine = ++generation
        val app = applicationContext
        worker.execute {
            val fresh = try { AgentLink(app) } catch (_: Exception) { return@execute }
            main.post { if (mine != generation || !wanted) closeLater(fresh) else startStream(mine, fresh) }
        }
    }

    private fun startStream(mine: Int, fresh: AgentLink) {
        link = fresh
        // /api/state's "event" frames carry every PanelEvent the agent queued (notify, goto, approval, approval-done,
        // push…); the SSE event name on the wire is always literally "event", the real kind is data.kind (PushStore.Emit).
        // "open" (AgentStream's own pseudo-event, fired on every successful (re)connect, including the first) also
        // triggers a reconcile: whatever finished while the stream was down (device asleep, Wi-Fi switching, the
        // agent restarting) sent no event this stream ever saw, and without this its notification would sit there
        // until the next real "approval"/"approval-done" happens to arrive (2026-12-25, found after a
        // notification stayed even though it had already been answered).
        stream = AgentStream(fresh, "/api/stream", readTimeoutMs = 40_000,
            retryMinMs = 2_000, retryMaxMs = 60_000, refusedRetryMs = 60_000, rotateOnWifi = false) { event, data ->
            if (mine != generation) return@AgentStream
            if (event == "open") { worker.execute { if (mine == generation) reconcileWithServer(fresh) }; return@AgentStream }
            if (event != "event") return@AgentStream
            when (try { JSONObject(data).optString("kind") } catch (_: Exception) { "" }) {
                "approval", "approval-done" -> worker.execute { if (mine == generation) reconcileWithServer(fresh) }
            }
        }.also { it.start() }
    }

    /** Fetches the open list and makes the notification tray match it: posts one for every open card not already
     *  there, cancels every "approval"-tagged notification no longer open. Comparing against the tray itself
     *  ([activeApprovalIds]) instead of a memory set means this one call recovers from both ways memory can lie: an
     *  "approval-done" missed while the stream was down (caught by calling this on every "open" above), and the
     *  service's own process dying and forgetting what it had shown before (memory does not survive that; the tray
     *  does). Not fetching at all (`items == null`) leaves the tray exactly as is and tries again next time —
     *  treating "could not reach the agent" as "nothing is open" would wipe notifications for requests still open.
     *
     *  The tray alone is not enough, though (2026-12-25 second round, stale/repeat alerts still showing up): a
     *  card the phone swiped away or tapped open (autoCancel) is gone from the tray while still open on the server,
     *  so comparing against the tray alone would show it again right here — [notifiedIds] (persisted, survives this
     *  process dying) remembers every id ever shown so it is not. And a card [answered] just cancelled from inside
     *  the app can still be in the very list this fetch started reading before that happened — [recentlyAnswered]
     *  (in memory; the race only spans one fetch) keeps it from being shown again by this same reconcile. */
    private fun reconcileWithServer(current: AgentLink) {
        val items = pendingApprovals(current) ?: return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val active = activeApprovalIds(manager) ?: return // API < 23: nothing to compare the list against
        cancelAnonymousApprovalNotifications(manager) // 0.13.22 and earlier posted with no EXTRA_APPROVAL_ID at all
        val byId = items.associateBy { it.id }
        val openIds = byId.keys
        val notified = notifiedIds(this)
        val skip = active + notified + recentlyAnsweredIds()
        val (toShow, toCancel) = reconcile(openIds, skip)
        if (notifyWhenClosed(current)) for (id in toShow) byId.getValue(id).let { a -> main.post { postNotification(a) } }
        for (id in toCancel) main.post { cancelNotification(id) }
        setNotifiedIds(this, (notified intersect openIds) + toShow)
    }

    /** The ids genuinely showing in the notification tray right now ([EXTRA_APPROVAL_ID] on each one), not a set
     *  kept in memory — the real source of truth a memory set cannot be out of sync with. Null before API 23, where
     *  [NotificationManager.getActiveNotifications] does not exist (that case is left alone, not treated as empty). */
    private fun activeApprovalIds(manager: NotificationManager): Set<String>? {
        if (Build.VERSION.SDK_INT < 23) return null
        return try {
            manager.activeNotifications.asSequence().filter { it.tag == NOTIFICATION_TAG }
                .mapNotNull { it.notification.extras.getString(EXTRA_APPROVAL_ID) }.toSet()
        } catch (_: Exception) { null }
    }

    /** 0.13.22 and earlier posted the "approval" tag without [EXTRA_APPROVAL_ID] at all, so [activeApprovalIds]
     *  cannot read an id back out of one and it is invisible to [reconcile] on both sides of the comparison — it
     *  would neither be recognized as "already shown" nor ever get cancelled. Cleared outright on the first
     *  reconcile after the update, same as it would have been cancelled on an "approval-done" in the old build. */
    private fun cancelAnonymousApprovalNotifications(manager: NotificationManager) {
        if (Build.VERSION.SDK_INT < 23) return
        try {
            for (sbn in manager.activeNotifications) {
                if (sbn.tag == NOTIFICATION_TAG && sbn.notification.extras.getString(EXTRA_APPROVAL_ID) == null) {
                    manager.cancel(sbn.tag, sbn.id)
                }
            }
        } catch (_: Exception) {}
    }

    private fun notifiedIds(context: Context): Set<String> =
        context.getSharedPreferences(NOTIFIED_PREFS, Context.MODE_PRIVATE).getStringSet(NOTIFIED_KEY, null)?.toSet() ?: emptySet()

    private fun setNotifiedIds(context: Context, ids: Set<String>) {
        context.getSharedPreferences(NOTIFIED_PREFS, Context.MODE_PRIVATE).edit().putStringSet(NOTIFIED_KEY, ids.toHashSet()).apply()
    }

    private fun recentlyAnsweredIds(): Set<String> {
        val now = System.currentTimeMillis()
        synchronized(recentlyAnswered) {
            recentlyAnswered.entries.removeAll { now - it.value > ANSWERED_GRACE_MS }
            return recentlyAnswered.keys.toSet()
        }
    }

    internal data class PendingApproval(val id: String, val source: String, val project: String, val tool: String, val expiresAt: Long)

    private fun pendingApprovals(current: AgentLink): List<PendingApproval>? = try {
        val reply = current.request("GET", "/api/approvals")
        val text = reply.body.use { if (reply.code == 200) it.bufferedReader(Charsets.UTF_8).readText() else null } ?: return null
        val items = JSONObject(text).optJSONArray("items") ?: return emptyList()
        (0 until items.length()).map { i ->
            val o = items.getJSONObject(i)
            PendingApproval(o.optString("id"), o.optString("source", "Claude Code"), o.optString("project", ""),
                o.optString("tool", ""), o.optLong("expiresAt", 0L))
        }
    } catch (_: Exception) { null }

    /** Cached for a minute, like [BridgeConfigCache]: not knowing counts as on, so a request that would otherwise be
     *  silently missed is still announced. */
    private var notifyKnown: Boolean? = null
    private var notifyNextAsk = 0L
    private fun notifyWhenClosed(current: AgentLink): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now >= notifyNextAsk) {
            val answer = try {
                val reply = current.request("GET", "/api/config")
                val text = reply.body.use { if (reply.code == 200) it.bufferedReader(Charsets.UTF_8).readText() else null }
                text?.let { JSONObject(it).optJSONObject("config")?.optJSONObject("display")?.optBoolean("notifyWhenClosed", true) }
            } catch (_: Exception) { null }
            if (answer != null) { notifyKnown = answer; notifyNextAsk = now + 60_000 } else notifyNextAsk = now + 10_000
        }
        return notifyKnown ?: true
    }

    // Same English keys as AH_TOOL_KEY in main.js (the in-app card/history use the JS i18n system instead;
    // this native notification has none, so it needs its own string-resource lookup for the same set).
    private fun localizedTool(tool: String): String = when (tool) {
        "Run a command" -> getString(R.string.approval_tool_bash)
        "Edit a file" -> getString(R.string.approval_tool_edit)
        "Write a file" -> getString(R.string.approval_tool_write)
        "Edit a notebook" -> getString(R.string.approval_tool_notebookEdit)
        "Fetch a web page" -> getString(R.string.approval_tool_webFetch)
        "Search the web" -> getString(R.string.approval_tool_webSearch)
        "Read a file" -> getString(R.string.approval_tool_read)
        "Claude has a question" -> getString(R.string.approval_tool_askUserQuestion)
        else -> tool
    }

    internal fun postNotification(a: PendingApproval) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // The in-app card already shows this request while the panel is on screen: a loud heads-up on top of it
        // would only cover the card's own title and project name (2026-12-27). Posting to the tray still happens
        // either way (answered()/reconcileWithServer()'s diff against the tray needs it there), just quietly.
        val quiet = MainActivity.isForeground
        val channel = if (quiet) QUIET_CHANNEL else CHANNEL
        if (Build.VERSION.SDK_INT >= 26) {
            val importance = if (quiet) NotificationManager.IMPORTANCE_LOW else NotificationManager.IMPORTANCE_HIGH
            val name = getString(if (quiet) R.string.approval_notify_channel_quiet else R.string.approval_notify_channel)
            val ch = NotificationChannel(channel, name, importance)
            if (!quiet) ch.enableVibration(true)
            manager.createNotificationChannel(ch)
        }
        val immutable = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        val open = PendingIntent.getActivity(this, a.id.hashCode(),
            packageManager.getLaunchIntentForPackage(packageName)?.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                ?: Intent(this, MainActivity::class.java),
            immutable or PendingIntent.FLAG_UPDATE_CURRENT)
        val title = getString(R.string.approval_notify_title, a.source)
        val tool = localizedTool(a.tool)
        val text = if (a.project.isNotEmpty()) "$tool \u2014 ${a.project}" else tool
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, channel)
            else @Suppress("DEPRECATION") Notification.Builder(this).setPriority(if (quiet) Notification.PRIORITY_LOW else Notification.PRIORITY_HIGH)
                .let { if (quiet) it else it.setVibrate(longArrayOf(0, 250, 150, 250)) }
        // the real id, not just its hashCode (the notify() id below): activeApprovalIds() reads this back to know
        // which open card each notification on screen is for, without keeping its own copy anywhere.
        builder.setSmallIcon(R.drawable.ic_tile).setContentTitle(title).setContentText(text)
            .setContentIntent(open).setAutoCancel(true).addExtras(Bundle().apply { putString(EXTRA_APPROVAL_ID, a.id) })
        // expires with the request itself even if the stream never says so again (phone asleep, Wi-Fi gone) —
        // except a no-limit card (2026-12-25, see timeoutAfterOrNull), which is left to sit until answered or
        // withdrawn instead of silently vanishing on its own.
        if (Build.VERSION.SDK_INT >= 26) timeoutAfterOrNull(a.expiresAt, System.currentTimeMillis())?.let { builder.setTimeoutAfter(it) }
        try { manager.notify(NOTIFICATION_TAG, a.id.hashCode(), builder.build()) } catch (_: Exception) {}
    }

    private fun cancelNotification(id: String) {
        try { (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIFICATION_TAG, id.hashCode()) } catch (_: Exception) {}
    }

    private fun stopStream() {
        stream?.stop(); stream = null
        link?.let { closeLater(it) }; link = null
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        activeApprovalIds(manager)?.forEach { cancelNotification(it) }
    }

    private fun closeLater(old: AgentLink) { worker.execute { try { old.close() } catch (_: Exception) {} } }

    private fun goForeground() {
        val immutable = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        val open = PendingIntent.getActivity(this, 1, packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(this, MainActivity::class.java), immutable or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(NotificationChannel(WATCH_CHANNEL, getString(R.string.approval_notify_watch_channel), NotificationManager.IMPORTANCE_LOW))
            Notification.Builder(this, WATCH_CHANNEL)
        } else @Suppress("DEPRECATION") Notification.Builder(this).setPriority(Notification.PRIORITY_MIN)
        val note = builder.setSmallIcon(R.drawable.ic_tile).setContentTitle(getString(R.string.approval_notify_watch_title))
            .setContentIntent(open).setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(WATCH_NOTIFICATION_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(WATCH_NOTIFICATION_ID, note)
    }

    override fun onDestroy() {
        generation++; wanted = false
        getSharedPreferences(AgentLink.PAIRING_PREFS, Context.MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(pairingChanged)
        try { connectivityManager?.unregisterNetworkCallback(networkCallback) } catch (_: Exception) {}
        stopStream()
        worker.shutdown()
        super.onDestroy()
    }

    companion object {
        internal const val CHANNEL = "approval-notify"
        /** Same tag/id scheme as [CHANNEL] (posted while [MainActivity.isForeground]): the tray entry still exists
         *  for [reconcileWithServer]'s diff and for [answered] to cancel, it just does not pop up or make a sound. */
        internal const val QUIET_CHANNEL = "approval-notify-quiet"
        private const val WATCH_CHANNEL = "approval-notify-watch"
        private const val WATCH_NOTIFICATION_ID = 9
        internal const val NOTIFICATION_TAG = "approval"
        private const val EXTRA_APPROVAL_ID = "approvalId"
        /** How much longer than the server's own ExpiresAt a notification's setTimeoutAfter waits, so a phone clock
         *  running a little behind the computer's does not make it vanish while the request could still be live. */
        private const val CLOCK_SKEW_GRACE_MS = 10_000L
        /** A remaining time at or past this is a no-limit card (server sends ten years out), not a real countdown:
         *  real timeouts are clamped to at most an hour plus change (ClaudeHook.HookTimeoutSec). One day of
         *  headroom keeps a very large but real future value (there is none today) from being misread as unlimited. */
        internal const val NO_LIMIT_THRESHOLD_MS = 24 * 3600 * 1000L

        /** setTimeoutAfter's argument for a card expiring at [expiresAt], or null to set none: 0/negative (no
         *  expiry sent at all) and a no-limit card ([NO_LIMIT_THRESHOLD_MS] or beyond) both get no timeout, an
         *  already-past expiresAt still posts (but with no further countdown) rather than silently disappearing,
         *  and [CLOCK_SKEW_GRACE_MS] covers a phone clock running a little behind the computer's. Pure (no Android
         *  dependency) so it is unit-testable like [reconcile]. */
        internal fun timeoutAfterOrNull(expiresAt: Long, now: Long): Long? {
            if (expiresAt <= 0) return null
            val remaining = expiresAt - now + CLOCK_SKEW_GRACE_MS
            return if (remaining in 1 until NO_LIMIT_THRESHOLD_MS) remaining else null
        }
        /** Every id ever shown, persisted (survives this process dying) so a card the phone dismissed with a swipe
         *  or a tap (autoCancel) — gone from the tray, still open on the server — is not posted again the next time
         *  something reconciles; pruned back down to only ids still open each time (see [reconcileWithServer]). */
        private const val NOTIFIED_PREFS = "approval_notified"
        private const val NOTIFIED_KEY = "ids"
        /** How long an id stays in [recentlyAnswered] after [answered]: longer than one reconcile's own fetch can
         *  take, so a fetch already in flight when the app answers cannot still show the card from its stale list. */
        private const val ANSWERED_GRACE_MS = 30_000L
        private val recentlyAnswered = java.util.Collections.synchronizedMap(HashMap<String, Long>())

        /** Always kept running once paired at all: whether a request actually reaches the phone depends on the
         *  computer's own "Ask on the phone" switch, and whether it alerts loudly on
         *  Settings › General › AI coding agent permission prompts › "Notify … while PhoneBox is closed". */
        fun sync(context: Context) {
            val app = context.applicationContext
            val intent = Intent(app, ApprovalNotifyService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(intent) else app.startService(intent)
            } catch (_: Exception) {}
        }

        /** Called the instant the web UI's own Allow/Deny/answer is accepted by the agent (MainActivity's bridge),
         *  so the notification does not sit waiting for the stream's "approval-done" — which can lag behind, or be
         *  missed outright if the stream happens to be reconnecting right then. */
        fun answered(context: Context, id: String) {
            synchronized(recentlyAnswered) { recentlyAnswered[id] = System.currentTimeMillis() }
            try { (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIFICATION_TAG, id.hashCode()) } catch (_: Exception) {}
        }

        /** The ids to post (open on the server, not yet on screen) and to cancel (on screen, no longer open) — a
         *  pure comparison with no Android dependency, so it can be unit-tested without a notification manager. */
        internal fun reconcile(openIds: Set<String>, activeIds: Set<String>): Pair<List<String>, List<String>> =
            openIds.filter { it !in activeIds } to activeIds.filter { it !in openIds }
    }
}
