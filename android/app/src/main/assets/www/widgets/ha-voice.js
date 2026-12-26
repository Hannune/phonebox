import { API, PANEL_HEADERS, bridge, curPage, h, haptic, icon, pages, store, t } from '../main.js';
import { W } from '../registry.js';
import { dictationErrors, dictationSessions } from './dictation-session.js';

// --- hidden "speech recognition speed test" screen (2026-12-19 spec): long-press the mic to open it. Not on main.js's
// `bridge` allow-list — calls the native sttSpeed* methods directly, the same way voice-chat.js's `native()`
// helper does, since this is a diagnostic screen and not part of the normal Home Assistant voice flow.
const sttSpeedNative = (method, ...args) => {
  if (typeof Android === 'undefined' || !window.__phoneboxKey || typeof Android[method] !== 'function') return null;
  try { return Android[method](window.__phoneboxKey, ...args); } catch (_) { return null; }
};
const SV_HOLD_MS = 700;
const SV_SENTENCES = [
  'Tell me today\'s schedule',
  'What time is it right now',
  'Check the report I sent yesterday for any wrong numbers and tell me',
  'If there\'s somewhere I need to stop before going to the office tomorrow morning, list it in order',
  'So what I was trying to say was uh (pause over 1 second) let\'s move that meeting to next week',
];
const SV_ROWS = [
  { mode: 'A', net: 'wifi', label: 'A · Wi-Fi' },
  { mode: 'A', net: 'cellular', label: 'A · Cellular' },
  { mode: 'B', net: 'wifi', label: 'B · Wi-Fi' },
  { mode: 'B', net: 'cellular', label: 'B · Cellular' },
];
const SV_STATE_KEY = 'sttSpeedProgress';
const svRowKey = (mode, net) => `${mode}:${net === 'wifi' ? 'wifi' : 'cellular'}`;

function svLoadState() {
  const saved = store.get(SV_STATE_KEY, null);
  const done = {};
  for (const row of SV_ROWS) done[svRowKey(row.mode, row.net)] = [false, false, false, false, false];
  if (saved && typeof saved === 'object') {
    for (const key of Object.keys(done)) {
      const arr = Array.isArray(saved.done?.[key]) ? saved.done[key] : null;
      if (arr) for (let i = 0; i < 5; i++) done[key][i] = arr[i] === true;
    }
  }
  const sentenceIndex = Number.isInteger(saved?.sentenceIndex) && saved.sentenceIndex >= 1 && saved.sentenceIndex <= 5
    ? saved.sentenceIndex : 1;
  return { done, sentenceIndex };
}
function svSaveState(state) {
  store.set(SV_STATE_KEY, state);
}

const svOnEventHandlers = new Set();
window.onSttSpeedEvent = (r) => {
  for (const fn of [...svOnEventHandlers]) fn(r || {});
};

// Tap-to-talk for Home Assistant: the existing Android Dictation recognizer provides one-shot STT.
const MAX_CHARS = 1000;
const VOICE_REQUEST_TIMEOUT_MS = 40_000;
const haVoiceSpeechHandlers = new Set();
let haVoiceSpeechOwner = null;
window.onHaVoiceSpeechChanged = (active) => {
  const owner = haVoiceSpeechOwner;
  const playing = Boolean(active);
  for (const handler of [...haVoiceSpeechHandlers]) handler(playing, owner);
  if (!playing) haVoiceSpeechOwner = null;
};

const haVoiceNativeRequests = new Map();
let haVoiceNativeRequestId = 0;
window.onHaVoiceResult = (result) => {
  const requestId = Number(result?.requestId) || 0;
  const entry = haVoiceNativeRequests.get(requestId);
  if (!entry) return;
  haVoiceNativeRequests.delete(requestId);
  entry.resolve({
    status: Number(result?.status) || 0,
    body: String(result?.body || ''),
  });
};

W['ha-voice'] = {
  needs: [],
  create(box, { o, page, w }) {
    box.classList.add('dc', 'ha-voice');
    const wq = 'widget=' + encodeURIComponent(`${page.id}/${w.id}`);
    const mic = h('button', 'dc-mic', icon('mic'));
    mic.setAttribute('aria-label', t('w.haVoice.tap'));
    const said = h('div', 'dc-text');
    const note = h('div', 'dc-note');
    box.append(mic, said, note);
    note.textContent = '';

    // --- "speech recognition speed test" screen: same box, swapped in for mic/said/note while open --------------------
    const svClose = h('button', 'sv-close', icon('x'));
    svClose.type = 'button';
    svClose.setAttribute('aria-label', 'Close');
    const svSentence = h('div', 'sv-sentence');
    const svGrid = h('div', 'sv-grid');
    const svModeA = h('button', 'tbw-btn2', 'Mode A');
    svModeA.type = 'button';
    const svModeB = h('button', 'tbw-btn2', 'Mode B');
    svModeB.type = 'button';
    const svStop = h('button', 'tbw-btn2 danger', 'Stop');
    svStop.type = 'button';
    svStop.hidden = true;
    const svBar = h('div', 'tbw-actions', svModeA, svModeB, svStop);
    const svStatus = h('div', 'sv-status');
    const svResult = h('div', 'dc-note sv-result');
    const svView = h('div', 'sv-view', svClose, svSentence, svGrid, svBar, svStatus, svResult);
    svView.hidden = true;
    box.append(svView);

    let svOpen = false;
    let svRunning = false;
    let svState = svLoadState();

    function svCellLabel(row, col) {
      return svState.done[svRowKey(row.mode, row.net)][col] ? '✓' : String(col + 1);
    }
    function svRenderGrid() {
      const rows = SV_ROWS.map((row) => {
        const cells = [0, 1, 2, 3, 4].map((col) => {
          const done = svState.done[svRowKey(row.mode, row.net)][col];
          const cur = !done && col === svState.sentenceIndex - 1;
          const cell = h('div', 'sv-cell' + (done ? ' done' : '') + (cur ? ' cur' : ''), svCellLabel(row, col));
          return cell;
        });
        return h('div', 'sv-row', h('div', 'sv-rowlabel', row.label), ...cells);
      });
      svGrid.replaceChildren(...rows);
    }
    function svRenderSentence() {
      svSentence.textContent = `${svState.sentenceIndex}. ${SV_SENTENCES[svState.sentenceIndex - 1]}`;
    }
    function svRender() {
      svRenderSentence();
      svRenderGrid();
      svModeA.disabled = svRunning;
      svModeB.disabled = svRunning;
      svStop.hidden = !svRunning;
    }

    function svOpenView() {
      svOpen = true;
      mic.hidden = true; said.hidden = true; note.hidden = true;
      svView.hidden = false;
      svStatus.textContent = '';
      svResult.textContent = '';
      svRender();
      refreshWatch();
    }
    function svCloseView() {
      svOpen = false;
      if (svRunning) { sttSpeedNative('sttSpeedStop'); svRunning = false; }
      svView.hidden = true;
      mic.hidden = false; said.hidden = false; note.hidden = false;
      refreshWatch();
    }

    function svStart(mode) {
      if (svRunning) return;
      if (sttSpeedNative('sttSpeedAvailable') !== true) {
        svStatus.textContent = 'This phone does not support speech recognition';
        return;
      }
      haptic();
      svRunning = true;
      svStatus.textContent = 'Listening…';
      svResult.textContent = '';
      svRender();
      refreshWatch();
      const started = sttSpeedNative('sttSpeedStart', mode, svState.sentenceIndex);
      if (started !== true) {
        // a permission prompt just went up, or nothing started: wait for a native event, but don't look stuck
        svStatus.textContent = 'Please check microphone permission';
      }
    }

    function svHandleEvent(r) {
      if (!svOpen) return;
      if (r.kind === 'listening') {
        svStatus.textContent = 'Listening…';
      } else if (r.kind === 'stt_final') {
        svStatus.textContent = `Transcribed: ${r.text || ''}\nRequesting verdict…`;
      } else if (r.kind === 'done') {
        svRunning = false;
        const key = svRowKey(r.mode, r.net);
        if (svState.done[key]) {
          svState.done[key][svState.sentenceIndex - 1] = true;
          svState.sentenceIndex = (svState.sentenceIndex % 5) + 1;
          svSaveState(svState);
        }
        const secs = Number.isFinite(r.latencyMs) ? (r.latencyMs / 1000).toFixed(1) : '-';
        svResult.textContent = `Transcribed: ${r.text || ''}\nVerdict: ${r.verdict || ''}\n${secs}s from stop to verdict`;
        svStatus.textContent = '';
        svRender();
        refreshWatch();
      } else if (r.kind === 'error') {
        svRunning = false;
        svStatus.textContent = '';
        svResult.textContent = r.message || 'An error occurred';
        refreshWatch();
        svRender();
      }
    }
    svOnEventHandlers.add(svHandleEvent);

    svClose.onclick = () => { haptic(); svCloseView(); };
    svModeA.onclick = () => svStart('A');
    svModeB.onclick = () => svStart('B');
    svStop.onclick = () => { haptic(); sttSpeedNative('sttSpeedStop'); };

    let svHoldTimer = 0;
    let svHeld = false;
    mic.addEventListener('pointerdown', (e) => {
      if (e.pointerType === 'mouse' && e.button !== 0) return;
      svHeld = false;
      svHoldTimer = setTimeout(() => { svHeld = true; svHoldTimer = 0; haptic(); svOpenView(); }, SV_HOLD_MS);
    });
    const svCancelHold = () => { if (svHoldTimer) { clearTimeout(svHoldTimer); svHoldTimer = 0; } };
    for (const ev of ['pointerup', 'pointercancel', 'pointerleave']) mic.addEventListener(ev, svCancelHold);

    let alive = true;
    let session = 0;
    let watch = 0;
    let processing = false;
    let speechActive = false;
    let ownsSpeech = false;
    let requestGeneration = 0;
    let activeController = null;
    let successTimer = 0;
    let responseTimer = 0;
    let ttsResponsePending = false;
    const RESPONSE_CLEAR_MS = 6000;
    const TTS_CLEAR_MS = 3000;
    const can = !!(bridge && bridge.listen && bridge.canListen);
    const visible = () => !document.body.classList.contains('night') && pages[curPage] === page && !box.closest('.stack-item:not(.active)');

    const clearSuccessTimer = () => {
      if (successTimer) clearTimeout(successTimer);
      successTimer = 0;
      mic.classList.remove('success');
    };
    const clearResponseTimer = () => {
      if (responseTimer) clearTimeout(responseTimer);
      responseTimer = 0;
    };
    const clearTemporaryResponse = () => {
      clearResponseTimer();
      ttsResponsePending = false;
      clearSuccessTimer();
      said.textContent = '';
      note.textContent = '';
    };
    const scheduleResponseClear = (generation, delay) => {
      clearResponseTimer();
      responseTimer = setTimeout(() => {
        if (!alive || generation !== requestGeneration) return;
        clearTemporaryResponse();
      }, delay);
    };

    const refreshWatch = () => {
      const active = alive && (session || processing || speechActive || svOpen || svRunning);
      if (active && !watch) watch = setInterval(guard, 500);
      else if (!active && watch) { clearInterval(watch); watch = 0; }
    };
    const endListening = (utteranceId = session) => {
      if (!utteranceId || utteranceId !== session) return;
      dictationSessions.delete(utteranceId);
      session = 0;
      mic.classList.remove('on');
      refreshWatch();
    };
    const invalidateRequest = () => {
      requestGeneration++;
      if (activeController) activeController.abort();
      activeController = null;
      processing = false;
      clearResponseTimer();
      ttsResponsePending = false;
      refreshWatch();
    };
    const stopSpeech = () => {
      ttsResponsePending = false;
      clearResponseTimer();
      if (ownsSpeech && bridge?.stopHaVoice) bridge.stopHaVoice();
      if (haVoiceSpeechOwner === speechChanged) haVoiceSpeechOwner = null;
      ownsSpeech = false;
      speechActive = false;
      refreshWatch();
    };
    const guard = () => {
      if (visible()) { refreshWatch(); return; }
      if (svOpen) svCloseView();
      if (session) {
        bridge.cancelListening(session);
        endListening();
      }
      if (processing || activeController) {
        invalidateRequest();
      }
      clearTemporaryResponse();
      if (speechActive) {
        stopSpeech();
      }
      refreshWatch();
    };
    const speechChanged = (active, owner) => {
      if (!alive) return;
      if (active && owner === speechChanged) {
        ownsSpeech = true;
        speechActive = true;
      } else {
        if (!active) ownsSpeech = false;
        speechActive = false;
        if (!active && ttsResponsePending && owner === speechChanged) {
          ttsResponsePending = false;
          scheduleResponseClear(requestGeneration, TTS_CLEAR_MS);
        }
      }
      refreshWatch();
    };
    haVoiceSpeechHandlers.add(speechChanged);

    async function process(text) {
      if (!alive || !visible()) { guard(); return; }
      if (o.control !== true) {
        clearTemporaryResponse();
        note.textContent = t('w.haVoice.controlOff');
        scheduleResponseClear(++requestGeneration, RESPONSE_CLEAR_MS);
        return;
      }
      // The recognized transcript is sent directly to the Agent and then to Home Assistant as free text.
      const clean = String(text).replace(/[\u0000-\u001f\u007f-\u009f\u2028\u2029]+/g, ' ').trim()
        .split(/\s+/).filter(Boolean).join(' ');
      if (!clean) {
        clearTemporaryResponse();
        note.textContent = t('w.dictate.noMatch');
        scheduleResponseClear(++requestGeneration, RESPONSE_CLEAR_MS);
        return;
      }
      if (clean.length > MAX_CHARS) {
        clearTemporaryResponse();
        note.textContent = t('w.haVoice.tooLong');
        scheduleResponseClear(++requestGeneration, RESPONSE_CLEAR_MS);
        return;
      }

      invalidateRequest();
      const generation = ++requestGeneration;
      processing = true;
      clearTemporaryResponse();
      mic.classList.add('processing');
      mic.setAttribute('aria-busy', 'true');
      refreshWatch();
      const ctl = new AbortController();
      activeController = ctl;
      let deadlineExpired = false;
      const timer = setTimeout(() => {
        deadlineExpired = true;
        ctl.abort();
      }, VOICE_REQUEST_TIMEOUT_MS);
      let body = null;
      let responseStatus = 0;
      try {
        let r;
        if (bridge?.postHaVoice) {
          const nativeRequestId = ++haVoiceNativeRequestId;
          const native = await new Promise((resolve, reject) => {
            const entry = {
              resolve,
              reject,
              abort: () => {
                haVoiceNativeRequests.delete(nativeRequestId);
                bridge.cancelHaVoice?.(nativeRequestId);
                reject(new DOMException('Aborted', 'AbortError'));
              },
            };
            haVoiceNativeRequests.set(nativeRequestId, entry);
            if (ctl.signal.aborted) entry.abort();
            else ctl.signal.addEventListener('abort', entry.abort, { once: true });
            let accepted = false;
            try {
              accepted = bridge.postHaVoice(
                nativeRequestId,
                `/api/conversation/process?${wq}`,
                JSON.stringify({ text: clean }),
                VOICE_REQUEST_TIMEOUT_MS,
              ) === true;
            } catch (_) {
              accepted = false;
            }
            if (!accepted) {
              haVoiceNativeRequests.delete(nativeRequestId);
              reject(new Error('Native request could not be started'));
            }
          });
          const status = native.status;
          r = {
            ok: status >= 200 && status < 300,
            status,
            json: async () => {
              const text = native.body.trim();
              return text ? JSON.parse(text) : null;
            },
          };
        } else {
          r = await fetch(`${API}/conversation/process?${wq}`, {
            method: 'POST', cache: 'no-store', signal: ctl.signal,
            body: JSON.stringify({ text: clean }),
            headers: {
              ...PANEL_HEADERS,
              'Content-Type': 'application/json',
              'X-PhoneBox-Timeout': String(VOICE_REQUEST_TIMEOUT_MS),
            },
          });
        }
        responseStatus = r.status;
        try { body = await r.json(); } catch (_) {}
        if (!alive || generation !== requestGeneration) return;
        if (!visible()) { guard(); return; }
        if (!r.ok) throw new Error(body?.error || `HTTP ${r.status}`);
        const answer = typeof body?.reply === 'string' ? body.reply.trim() : '';
        if (!answer) throw new Error(t('w.haVoice.noReply'));
        if (alive && visible() && generation === requestGeneration) {
          said.textContent = answer;
          note.textContent = '';
          mic.classList.remove('success');
          void mic.offsetWidth;
          mic.classList.add('success');
          clearTimeout(successTimer);
          successTimer = setTimeout(() => mic.classList.remove('success'), 900);
          if (o.tts === true && bridge?.speakHaVoice) {
            ttsResponsePending = true;
            haVoiceSpeechOwner = speechChanged;
            const started = bridge.speakHaVoice(answer, String(o.language || '').trim());
            if (started === true) {
              ownsSpeech = true;
              speechActive = true;
            } else {
              ttsResponsePending = false;
              if (haVoiceSpeechOwner === speechChanged) haVoiceSpeechOwner = null;
              ownsSpeech = false;
              speechActive = false;
              scheduleResponseClear(generation, TTS_CLEAR_MS);
            }
            refreshWatch();
          } else {
            scheduleResponseClear(generation, RESPONSE_CLEAR_MS);
          }
        }
      } catch (e) {
        if (alive && visible() && generation === requestGeneration) {
          const errorCode = body?.errorCode;
          let message = '';
          if (e?.name === 'AbortError' && deadlineExpired) message = t('w.haVoice.timeout');
          else if (errorCode) {
            const key = ({
              widgetDisabled: 'w.haVoice.widgetDisabled',
              nothingRecognized: 'w.haVoice.nothingRecognized',
              textTooLong: 'w.haVoice.tooLong',
              setupRequired: 'w.haVoice.setupRequired',
              responseTooLarge: 'w.haVoice.responseTooLarge',
              noReply: 'w.haVoice.noReply',
              timeout: 'w.haVoice.timeout',
              upstream: 'w.haVoice.didNotAnswer',
              unreadable: 'w.haVoice.unreadable',
              didNotAnswer: 'w.haVoice.didNotAnswer',
            })[errorCode];
            message = key ? t(key) : '';
          }
          if (!message) {
            const legacy = String(body?.error || e?.message || '').trim();
            const legacyKey = ({
              'the Home Assistant voice widget is not enabled': 'w.haVoice.widgetDisabled',
              'voice control is turned off': 'w.haVoice.controlOff',
              'nothing was recognized': 'w.haVoice.nothingRecognized',
              'the text is too long': 'w.haVoice.tooLong',
              'Set up Home Assistant in Settings › General': 'w.haVoice.setupRequired',
              'Home Assistant returned too much text': 'w.haVoice.responseTooLarge',
              'Home Assistant returned no spoken reply': 'w.haVoice.noReply',
              'Home Assistant did not answer': 'w.haVoice.didNotAnswer',
              'Home Assistant returned an unreadable answer': 'w.haVoice.unreadable',
            })[legacy];
            message = legacyKey ? t(legacyKey) : (legacy || t('w.offline'));
          }
          said.textContent = '';
          note.textContent = message;
          scheduleResponseClear(generation, RESPONSE_CLEAR_MS);
        }
      } finally {
        clearTimeout(timer);
        mic.classList.remove('processing');
        mic.removeAttribute('aria-busy');
        if (activeController === ctl) activeController = null;
        if (generation === requestGeneration) {
          processing = false;
          refreshWatch();
        }
      }
    }

    function onSpeech(kind, text, utteranceId) {
      if (!alive || utteranceId !== session) return;
      if (kind === 'ready') {
        clearTemporaryResponse();
        said.textContent = '';
        note.textContent = t('w.dictate.listening');
      } else if (kind === 'partial') {
        clearTemporaryResponse();
        said.textContent = text;
        note.textContent = '';
      } else if (kind === 'final') {
        endListening(utteranceId);
        if (!visible()) { guard(); return; }
        if (text.trim()) process(text);
        else { said.textContent = ''; note.textContent = t('w.dictate.noMatch'); }
      } else if (kind === 'error') {
        endListening(utteranceId);
        if (!visible()) { guard(); return; }
        invalidateRequest();
        clearTemporaryResponse();
        if (text !== 'cancelled') {
          note.textContent = t(dictationErrors[text] || 'w.dictate.noMatch');
          scheduleResponseClear(requestGeneration, RESPONSE_CLEAR_MS);
        } else {
          note.textContent = '';
        }
      }
    }

    mic.onclick = () => {
      if (svHeld) { svHeld = false; return; }
      haptic();
      if (o.control !== true) {
        clearTemporaryResponse();
        note.textContent = t('w.haVoice.controlOff');
        scheduleResponseClear(++requestGeneration, RESPONSE_CLEAR_MS);
        return;
      }
      if (!can) {
        clearTemporaryResponse();
        note.textContent = t('w.haVoice.update');
        scheduleResponseClear(++requestGeneration, RESPONSE_CLEAR_MS);
        return;
      }
      invalidateRequest();
      clearTemporaryResponse();
      if (speechActive) stopSpeech();
      if (session) { bridge.stopListening(session); return; }
      if (!bridge.canListen()) { said.textContent = ''; note.textContent = t('w.dictate.unavailable'); return; }
      session = bridge.listen(String(o.language || '').trim(), o.offline === true) || 0;
      if (!session) return;
      dictationSessions.set(session, onSpeech);
      refreshWatch();
      mic.classList.add('on');
    };

    if (!can) mic.setAttribute('aria-description', t('w.haVoice.update'));

    return {
      update() {
        guard();
        if (svOpen && !visible()) svCloseView();
      },
      destroy() {
        alive = false;
        if (session) {
          bridge.cancelListening(session);
          endListening();
        }
        invalidateRequest();
        clearTemporaryResponse();
        if (speechActive) stopSpeech();
        clearTimeout(successTimer);
        haVoiceSpeechHandlers.delete(speechChanged);
        if (watch) clearInterval(watch);
        watch = 0;
        svCancelHold();
        if (svOpen) svCloseView();
        svOnEventHandlers.delete(svHandleEvent);
      },
    };
  },
};
