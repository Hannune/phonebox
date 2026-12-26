import { h, haptic, idle, tp } from '../main.js';
import { W } from '../registry.js';

// Hands-free Gemma voice conversation (2026-12-19: just a page in PhoneBox for talking out loud like a real
// conversation — one tap on "Talk" just starts it — no press-to-talk button, this is driving-safe). One tap
// starts the whole listen → turn-end → Gemma answer → read aloud → listen loop; all
// of it (mic streaming, the turn-end-listen-v2 websocket, the phone TTS, barge-in) runs natively — see
// TalkSession.kt. This widget only shows the current phase and the start/end button, and relays the two taps.
//
// Not on main.js's `bridge` allow-list — called directly as `Android.talkStart(...)`, like voice-chat.js's and
// ha-voice.js's own native() helpers (same reason: those bridge methods are this widget's only caller).
const native = (method, ...args) => {
  if (typeof Android === 'undefined' || !window.__phoneboxKey || typeof Android[method] !== 'function') return null;
  try { return Android[method](window.__phoneboxKey, ...args); } catch (_) { return null; }
};
const hasBridge = () => typeof Android !== 'undefined' && !!window.__phoneboxKey && typeof Android.talkStart === 'function';

// window.onTalkEvent is one native-wide channel (TalkSession.kt is a single session, never more than one at a
// time), fanned out to whichever 'talk' widget instance is currently mounted — the same shape voice-chat.js
// uses for "voicechat.say", for the same reason: a widget can be destroyed and recreated (swiping pages) while
// the native side keeps running.
const receivers = new Set();
window.onTalkEvent = (r) => { for (const fn of [...receivers]) fn(r || {}); };

const PHASE_LABEL = {
  idle: () => tp('Talk'),
  listening: () => tp('Listening…'),
  thinking: () => tp('Thinking…'),
  speaking: () => tp('Reading the answer…'),
};

W['talk'] = {
  // 'tick' + `always` so a conversation left running on a page the user swiped away from (not the activity
  // pausing — TalkSession.kt's own onPause/onDestroy hook already covers that) still gets ended, the same way
  // voice-chat.js cuts its own mic/TTS off when its card is no longer the one on screen.
  needs: ['tick'],
  always: true,
  create(box, { o }) {
    let alive = true;
    let phase = 'idle'; // 'idle' | 'listening' | 'thinking' | 'speaking' | 'error'
    let errorMessage = '';

    const head = h('div', 'w-head', h('span', 's-label', o.title || tp('Talk')));
    const status = h('div', 'talk-status', PHASE_LABEL.idle());
    const errorNote = h('div', 'talk-error', '');
    errorNote.hidden = true;
    const mainBtn = h('button', 'talk-main-btn', tp('Talk'));
    mainBtn.type = 'button';
    const notReady = h('div', 'talk-note', tp('Voice features are not ready on this app version yet.'));
    notReady.hidden = hasBridge();

    box.append(head, status, errorNote, mainBtn, notReady);

    const visible = () => alive && !idle() && !box.closest('.stack-item:not(.active)');

    function render() {
      status.textContent = phase === 'error' ? tp('Could not talk') : (PHASE_LABEL[phase] || PHASE_LABEL.idle)();
      errorNote.hidden = phase !== 'error' || !errorMessage;
      errorNote.textContent = errorMessage;
      mainBtn.textContent = phase === 'idle' || phase === 'error' ? tp('Talk') : tp('End talk');
      mainBtn.classList.toggle('talk-main-btn-active', phase === 'listening' || phase === 'thinking' || phase === 'speaking');
      notReady.hidden = hasBridge();
    }
    render();

    function onEvent(r) {
      if (!alive) return;
      switch (r.kind) {
        case 'listening':
        case 'thinking':
        case 'speaking':
          phase = r.kind;
          errorMessage = '';
          break;
        case 'final':
        case 'answer':
          // Transcript/answer text is not shown here (spec: big button, few words) — only the phase matters
          // for a driving-safe screen. The native side already logs the turn.
          break;
        case 'ended':
          phase = 'idle';
          errorMessage = '';
          break;
        case 'error':
          phase = 'error';
          errorMessage = String(r.message || tp('Could not reach the computer.'));
          break;
        default:
          return;
      }
      render();
    }
    receivers.add(onEvent);

    mainBtn.addEventListener('click', () => {
      haptic();
      if (!hasBridge()) return;
      if (phase === 'idle' || phase === 'error') {
        errorMessage = '';
        const started = native('talkStart');
        if (started === true) { phase = 'listening'; render(); }
        // false: either already running (native-side state out of sync — the next onTalkEvent will correct
        // this widget) or the mic permission prompt just went up, which answers later through onPermission
        // and either starts for real (no event needed here to notice: Android then begins the session and
        // sends 'listening' on its own) or leaves this button exactly as it was for the user to tap again.
      } else {
        native('talkStop');
      }
    });

    return {
      update() {
        notReady.hidden = hasBridge();
        if (!visible() && phase !== 'idle' && phase !== 'error') native('talkStop');
      },
      destroy() {
        alive = false;
        receivers.delete(onEvent);
        if (phase !== 'idle' && phase !== 'error') native('talkStop');
      },
    };
  },
};
