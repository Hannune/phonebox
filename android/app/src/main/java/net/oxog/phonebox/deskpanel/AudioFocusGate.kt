package net.oxog.phonebox.deskpanel

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * The one place in the app that asks Android to pause the phone's own music/video for voice work (dictation,
 * voice-chat listen/speak, the sttspeed test, the ha-voice widget's listen/judge/speak) and lets it resume once
 * none is left running. Several of those can be in flight at once (the ha-voice widget hands off from Dictation
 * to its agent request to [HaVoiceTts] one JS tick at a time), so a count tracks how many callers hold the
 * focus; only the last [release] actually abandons it, and only after [GRACE_MS] with nothing re-acquiring in
 * the meantime - that grace is what keeps a quick hand-off between two of those steps (a release immediately
 * followed by the next step's acquire, with only a JS bridge call between them) from blipping someone else's
 * music back on and off. A step that holds the focus for a long stretch on its own (the judge request, a slow
 * answer) is unaffected either way: it is never released until the step itself finishes. [GRACE_MS] is sized
 * for a normal agent reply; an unusually slow one past that window lets the music resume for the rest of the
 * wait (a known gap - closing it fully would need the ha-voice/voice-chat agent request itself to hold the
 * focus, which is outside the files this gate was asked to touch).
 */
object AudioFocusGate {
    enum class Kind { EXCLUSIVE, TRANSIENT }

    private const val GRACE_MS = 6_000L
    private val handler = Handler(Looper.getMainLooper())
    private var count = 0
    private var heldKind: Kind? = null
    private var pendingAbandon: Runnable? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private var listener: AudioManager.OnAudioFocusChangeListener? = null

    /** Set once by MainActivity: quietly stops whatever voice work is running when another app takes the
     *  focus outright (AUDIOFOCUS_LOSS - a phone call, another app's exclusive playback), the same cleanup
     *  as onPause's, so losing the focus never leaves a dead recognizer or a crash behind it. */
    var onLoss: (() -> Unit)? = null

    @Synchronized
    fun acquire(context: Context, kind: Kind) {
        pendingAbandon?.let { handler.removeCallbacks(it) }
        pendingAbandon = null
        count++
        val wanted = if (kind == Kind.EXCLUSIVE || heldKind == Kind.EXCLUSIVE) Kind.EXCLUSIVE else Kind.TRANSIENT
        if (heldKind == null || (wanted == Kind.EXCLUSIVE && heldKind == Kind.TRANSIENT)) {
            request(context.applicationContext, wanted)
        }
    }

    @Synchronized
    fun release(context: Context) {
        if (count <= 0) return
        count--
        if (count == 0) {
            val appContext = context.applicationContext
            val r = Runnable { onGraceElapsed(appContext) }
            pendingAbandon = r
            handler.postDelayed(r, GRACE_MS)
        }
    }

    /** From MainActivity.onPause/onDestroy/onLoss: drops the hold at once, however many acquires are still
     *  outstanding - the voice work itself is being cancelled by the same path, so nothing is left to release
     *  it normally afterwards. */
    @Synchronized
    fun releaseAll(context: Context) {
        pendingAbandon?.let { handler.removeCallbacks(it) }
        pendingAbandon = null
        count = 0
        abandon(context.applicationContext)
    }

    @Synchronized
    private fun onGraceElapsed(context: Context) {
        pendingAbandon = null
        if (count == 0) abandon(context)
    }

    private fun request(context: Context, kind: Kind) {
        val am = audioManager ?: (context.getSystemService(Context.AUDIO_SERVICE) as AudioManager).also { audioManager = it }
        val durationHint = if (kind == Kind.EXCLUSIVE) AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE else AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
        val focusListener = AudioManager.OnAudioFocusChangeListener { change -> onFocusChange(change) }
        listener = focusListener
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(durationHint)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(focusListener, handler)
                .build()
            focusRequest = req
            am.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, durationHint)
        }
        heldKind = kind
    }

    private fun abandon(context: Context) {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
            focusRequest = null
        } else {
            @Suppress("DEPRECATION")
            listener?.let { am.abandonAudioFocus(it) }
        }
        listener = null
        heldKind = null
    }

    /** AUDIOFOCUS_LOSS: some other app now owns the focus outright, so this gate no longer actually holds
     *  anything - the next acquire must ask again - and whatever voice work is running is told to stop so it
     *  does not keep reading a mic or speaking under someone else's playback. LOSS_TRANSIENT(_CAN_DUCK) and
     *  GAIN need no action: nothing here plays through a stream that ducks, and losing output focus briefly
     *  does not revoke the microphone. */
    private fun onFocusChange(change: Int) {
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            heldKind = null
            focusRequest = null
            listener = null
            onLoss?.invoke()
        }
    }
}
