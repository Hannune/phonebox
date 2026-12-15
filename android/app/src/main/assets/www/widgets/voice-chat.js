import { h, haptic, idle, tp, tpv, cfg, store, api } from '../main.js';
import { W } from '../registry.js';

// Tap-and-hold voice conversation: records on the phone, sends the transcript to the PC agent's
// chat endpoint, and reads the reply back. The native bridge methods (voiceEngines, voiceSttStart,
// postVoiceChat, ...) are called directly, like phone-files.js does, instead of through the shared
// bridge wrapper: this widget is not on main.js's BRIDGE allow-list.
const native = (method, ...args) => {
  if (typeof Android === 'undefined' || !window.__phoneboxKey || typeof Android[method] !== 'function') return null;
  try { return Android[method](window.__phoneboxKey, ...args); } catch (_) { return null; }
};
const hasBridge = () => typeof Android !== 'undefined' && !!window.__phoneboxKey && typeof Android.voiceEngines === 'function';

const CHAT_TIMEOUT_MS = 40_000;
const MAX_HISTORY_TURNS = 8;

// Which PC endpoint a turn is sent to: 'gemma' (the existing /api/voicechat, answered directly) or 'relay'
// (/api/voicechat/relay, the agent hands it to a separate Claude-dispatch process and answers with a short
// ack). Persisted the same way this widget already persists nothing else user-facing — store.get/set, the
// localStorage wrapper every other widget's saved settings use (see controls.js's stopwatch, main.js's "aod").
const VOICE_CHAT_MODE_KEY = 'voiceChatMode';
const voiceModePath = (mode) => (mode === 'relay' ? '/api/voicechat/relay' : '/api/voicechat');

// VoiceChatRelay.cs (agent side) returns these as machine-readable codes, never a sentence, so the phone
// can show them translated; unrecognized codes (e.g. the non-relay path's own error text) fall through unchanged.
const RELAY_ERROR_TEXT = {
  relay_disabled: () => tp('The computer has not turned this mode on yet.'),
  relay_unreachable: () => tp('Could not reach the relay.'),
  relay_bad_answer: () => tp("Could not understand the relay's reply."),
  empty_text: () => tp('Nothing to send.'),
  text_too_long: () => tp('The message is too long.'),
};
const relayErrorText = (code) => (code && RELAY_ERROR_TEXT[code] ? RELAY_ERROR_TEXT[code]() : null);

// The relay's immediate "ack" reply can tag itself with one of these machine-readable keys (VoiceChatRelay.cs's
// AckKey, passed through unchanged); the phone shows the matching translated sentence instead of the relay's own
// ack text. An ack with no key, or a key not in this map, keeps showing the relay's ack text as before.
const RELAY_ACK_KEYS = new Set(['relay.ack.working', 'relay.ack.progress', 'relay.ack.raw', 'relay.ack.question', 'relay.ack.none']);
const relayAckText = (key) => (RELAY_ACK_KEYS.has(key) ? tp(key) : null);

// Fallback sentences for the sample-voice test, used only if `../voice-test/ko.json` cannot be fetched
// (the real file, shipped at assets/voice-test/ko.json, is read first). The text here is the Korean transcript
// of the ko*.wav speech samples it mirrors, not phone UI text, so it stays Korean on purpose: see
// android/app/src/main/assets/voice-test/README.md.
const VOICE_TEST_FALLBACK = [
  { file: 'ko1.wav', text: '안녕하세요, 오늘 날씨 어때요?' },
  { file: 'ko2.wav', text: '김치찌개 끓이는 법 알려줘' },
  { file: 'ko3.wav', text: '내일 아침 일곱 시에 깨워 줘' },
  { file: 'ko4.wav', text: '지금 몇 시인지 알려 줄래?' },
  { file: 'ko5.wav', text: '회의 자료를 정리해서 보내 주세요' },
];
let voiceTestSentencesPromise = null;
function loadVoiceTestSentences() {
  if (!voiceTestSentencesPromise) {
    voiceTestSentencesPromise = fetch('../voice-test/ko.json')
      .then((r) => (r.ok ? r.json() : Promise.reject(new Error('bad status'))))
      .then((list) => (Array.isArray(list) && list.length ? list : VOICE_TEST_FALLBACK))
      .catch(() => VOICE_TEST_FALLBACK);
  }
  return voiceTestSentencesPromise;
}

let sttSessionCounter = 0;
let chatRequestCounter = 0;
let ttsUtteranceCounter = 0;

// --- on-phone event log (VoiceLog.kt via the voiceLogAppend bridge method) -------------------
// One JSON object per call, each with its own "type"; VoiceLog.kt adds "seq" and "receivedAt" and queues it for
// upload to the agent (see PHONEBOX_VOICECHAT_LOG_DIR in PRIVACY.md). logTurn()/logTestTurn() below write the
// existing per-turn summary line (type "turn"/"test_turn", unchanged shape); logEvent() is every other moment this
// widget's code knows something happened, for diagnosing a problem without a microphone to reproduce it with.
function logEvent(type, fields) {
  native('voiceLogAppend', JSON.stringify({ type, at: new Date().toISOString(), ...fields }));
}

// window.onerror/onunhandledrejection are installed once per page load (module scope, not per widget instance):
// a crash anywhere in the panel's screen code is worth the same record, and this module loads once. Each handler
// calls through to logEvent only if the bridge is up; before pairing (no window.__phoneboxKey yet) there is nowhere
// to send it, and the error is left to the WebView's own console as before this change.
if (!window.__phoneboxVoiceLogErrorsInstalled) {
  window.__phoneboxVoiceLogErrorsInstalled = true;
  window.addEventListener('error', (e) => {
    if (!hasBridge()) return;
    logEvent('js_error', {
      message: String(e?.message || ''),
      source: String(e?.filename || ''),
      line: Number(e?.lineno) || 0,
      col: Number(e?.colno) || 0,
      stack: String(e?.error?.stack || ''),
    });
  });
  window.addEventListener('unhandledrejection', (e) => {
    if (!hasBridge()) return;
    const reason = e?.reason;
    logEvent('js_unhandled_rejection', {
      message: reason instanceof Error ? reason.message : String(reason ?? ''),
      stack: reason instanceof Error ? String(reason.stack || '') : '',
    });
  });
}

// Set on the first time a chat request can't reach the computer, cleared on the next one that does, so only the
// actual lost/restored edges are logged (not every single failed turn while offline).
let voiceChatWasOffline = false;

const voiceSttHandlers = new Map();
window.onVoiceStt = (r) => {
  const cb = voiceSttHandlers.get(Number(r?.sessionId) || 0);
  if (cb) cb(r || {});
};

const voiceTtsHandlers = new Map();
window.onVoiceTts = (r) => {
  const cb = voiceTtsHandlers.get(Number(r?.utteranceId) || 0);
  if (cb) cb(r || {});
};

const voiceChatHandlers = new Map();
window.onVoiceChatResult = (r) => {
  const requestId = Number(r?.requestId) || 0;
  const cb = voiceChatHandlers.get(requestId);
  if (!cb) return;
  voiceChatHandlers.delete(requestId);
  cb(r || {});
};

const voiceModelHandlers = new Set();
window.onVoiceModel = (r) => {
  for (const handler of [...voiceModelHandlers]) handler(r || {});
};

// --- "voicechat.say" events (agent pushes a reply for the Claude-relay mode) -----------------------
// main.js's handleEvent() calls this straight from the agent's push/poll stream (not the native bridge: this one
// is not a reply to a phone-initiated request, so there is no requestId to key a Map by). Every mounted
// 'voice-chat' widget instance (normally exactly one) registers a receiver below to show and, in turn, read the
// message; fanning out here rather than keeping one shared queue keeps each instance's own mic-phase/visibility
// gating (see pumpSayQueue() in create()) the only thing deciding when it actually speaks.
const voiceChatSayReceivers = new Set();
// The agent's own small backlog for this (see agent's VoiceChatSayStore.cs — separate from the general push/poll
// path, whose events are dropped after a minute): sayRecentSeq numbers one run of the agent's "voicechat.say"
// deliveries, present on both this live push and GET /api/voicechat/say/recent's backfill, so whichever arrives
// first is kept and the other is dropped here instead of read twice. seenSayRecentSeqs is capped: unbounded growth
// would leak over a long-running panel, and only recent seqs can ever repeat anyway.
let maxSayRecentSeq = 0;
const seenSayRecentSeqs = new Set();
function sayRecentSeqIsNew(seq) {
  if (!seq) return true; // an older agent without this field: cannot dedupe, so always accept (previous behavior)
  if (seenSayRecentSeqs.has(seq)) return false;
  seenSayRecentSeqs.add(seq);
  if (seenSayRecentSeqs.size > 200) seenSayRecentSeqs.delete(seenSayRecentSeqs.values().next().value);
  if (seq > maxSayRecentSeq) maxSayRecentSeq = seq;
  return true;
}
export function pushVoiceChatSay(data) {
  const item = {
    say: String(data?.say || ''),
    raw: data?.raw != null ? String(data.raw) : '',
    kind: String(data?.kind || ''),
    taskId: data?.taskId != null ? String(data.taskId) : '',
    ts: data?.ts || new Date().toISOString(),
  };
  if (!item.say) return;
  if (!sayRecentSeqIsNew(data?.sayRecentSeq)) return;
  for (const fn of [...voiceChatSayReceivers]) fn(item);
}

// Backfill for whatever pushVoiceChatSay() above missed while this panel was away longer than the general push/poll
// path's events last (a minute) — called from main.js's wokeUp() every time the app or this card becomes visible
// again. Harmless to call when nothing was missed: the agent answers with an empty list past the seq it already
// knows about. A failed fetch (agent unreachable right at wake) is simply retried at the next wake; nothing here
// needs its own retry loop.
export async function fetchVoiceChatSayBackfill() {
  let r;
  try { r = await api('/voicechat/say/recent?since=' + maxSayRecentSeq); } catch (_) { return; }
  for (const item of r?.items || []) pushVoiceChatSay(item);
}

/** Strips markdown and emoji from the AI reply before it is spoken; the screen keeps the original text. */
export function filterForSpeech(text) {
  return String(text || '')
    .replace(/```[\s\S]*?```/g, ' ')
    .replace(/`([^`]*)`/g, '$1')
    .replace(/!\[[^\]]*\]\([^)]*\)/g, ' ')
    .replace(/\[([^\]]*)\]\([^)]*\)/g, '$1')
    .replace(/^\s{0,3}#{1,6}\s+/gm, '')
    .replace(/\*\*([^*]+)\*\*/g, '$1')
    .replace(/__([^_]+)__/g, '$1')
    .replace(/(^|[^*])\*([^*\n]+)\*/g, '$1$2')
    .replace(/^\s*[-*+]\s+/gm, '')
    .replace(/^\s*\d+[.)]\s+/gm, '')
    .replace(/[\u{1F1E6}-\u{1FAFF}\u{2600}-\u{27BF}\u{2190}-\u{21FF}\u{2B00}-\u{2BFF}\u{FE0F}\u{200D}]/gu, '')
    .replace(/[ \t]+/g, ' ')
    .replace(/\n{3,}/g, '\n\n')
    .trim();
}

function formatBytes(n) {
  const v = Number(n) || 0;
  if (v <= 0) return '0 B';
  if (v < 1024) return `${v} B`;
  if (v < 1024 * 1024) return `${(v / 1024).toFixed(1)} KB`;
  if (v < 1024 * 1024 * 1024) return `${(v / (1024 * 1024)).toFixed(1)} MB`;
  return `${(v / (1024 * 1024 * 1024)).toFixed(2)} GB`;
}

function formatSeconds(ms) {
  if (ms == null || !Number.isFinite(Number(ms))) return '-';
  return `${(Number(ms) / 1000).toFixed(1)}s`;
}

W['voice-chat'] = {
  // 'tick' (every second, see main.js's tick()) is what calls update() below, which is how a reply being read aloud
  // or a recording in progress gets cut off and the button put back once this card is swiped away or the app is
  // backgrounded; `always` keeps that running even while this card isn't the one on screen, same as an alarm widget.
  needs: ['tick'],
  always: true,
  create(box, { o }) {
    let alive = true;
    let view = 'chat';
    const messages = []; // { role: 'user'|'assistant', content, timings, error }
    let engines = { stt: [], tts: [], selected: {} };
    const downloadState = new Map(); // "kind:id" -> { state, receivedBytes, totalBytes }

    let sttSession = 0;
    let micDown = false;
    let partialText = '';
    let micPhase = 'idle'; // idle | listening | transcribing | thinking | speaking
    let turnStart = 0;
    let sttMs = null;
    let sttEngineId = null;
    let chatCtl = null;
    let pendingUtteranceId = 0;
    let ttsPlaybackStart = 0;
    let ttsTimeoutHandle = 0;
    let voiceChatMode = store.get(VOICE_CHAT_MODE_KEY, 'gemma');
    if (voiceChatMode !== 'gemma' && voiceChatMode !== 'relay') voiceChatMode = 'gemma';
    let sayQueue = []; // pushed "voicechat.say" messages waiting to be read, oldest first

    const head = h('div', 'w-head', h('span', 's-label', o.title || tp('Voice chat')),
      h('span', 'vc-current', ''));
    const settingsToggle = h('button', 'vc-settings-btn', tp('Settings'));
    settingsToggle.type = 'button';
    head.append(settingsToggle);

    const notReady = h('div', 'vc-note', tp('Voice features are not ready on this app version yet.'));
    notReady.hidden = hasBridge();

    // --- chat view -------------------------------------------------------
    // Mode toggle: which PC endpoint a turn goes to. Both buttons are styled as clearly pressable (border,
    // background, a pressed state) because text alone doesn't signal that something is tappable — the chosen
    // one gets a third, brighter look (.vc-mode-active) so the current mode is obvious without reading the label.
    const gemmaModeBtn = h('button', 'vc-mode-btn');
    gemmaModeBtn.type = 'button';
    const relayModeBtn = h('button', 'vc-mode-btn', tp('Have Claude handle it'));
    relayModeBtn.type = 'button';
    const modeBar = h('div', 'vc-mode-bar', gemmaModeBtn, relayModeBtn);
    const modeNote = h('div', 'vc-mode-note', tp('The computer has not turned this mode on yet.'));
    modeNote.hidden = true;
    let modeNoteTimer = 0;

    function localAllowed() { return cfg.voiceChat?.enabled === true; }
    function relayAllowed() { return cfg.voiceChat?.relayEnabled === true; }
    function gemmaModeLabel() {
      const model = cfg.voiceChat?.modelLabel;
      return model ? tpv('Talk to {model} directly', { model }) : tp('Talk to the local model directly');
    }
    function renderModeButtons() {
      const local = localAllowed();
      // A local model that was on (voiceChatMode could be 'gemma') and just got turned off in Settings falls
      // back to the relay mode, same as an install that never had a local model configured.
      if (!local && voiceChatMode !== 'relay') {
        voiceChatMode = 'relay';
        store.set(VOICE_CHAT_MODE_KEY, 'relay');
      }
      gemmaModeBtn.hidden = !local;
      gemmaModeBtn.textContent = gemmaModeLabel();
      gemmaModeBtn.classList.toggle('vc-mode-active', voiceChatMode === 'gemma');
      relayModeBtn.classList.toggle('vc-mode-active', voiceChatMode === 'relay');
      relayModeBtn.classList.toggle('vc-mode-disabled', !relayAllowed());
    }
    function setVoiceChatMode(mode) {
      if (mode === voiceChatMode) return;
      voiceChatMode = mode;
      store.set(VOICE_CHAT_MODE_KEY, mode);
      logEvent('mode_changed', { mode });
      renderModeButtons();
    }
    gemmaModeBtn.addEventListener('click', () => { haptic(); setVoiceChatMode('gemma'); });
    relayModeBtn.addEventListener('click', () => {
      haptic();
      if (!relayAllowed()) {
        modeNote.hidden = false;
        if (modeNoteTimer) clearTimeout(modeNoteTimer);
        modeNoteTimer = setTimeout(() => { modeNote.hidden = true; }, 4000);
        return;
      }
      setVoiceChatMode('relay');
    });
    renderModeButtons();

    const msgList = h('div', 'vc-msgs');
    const partialRow = h('div', 'vc-partial');
    partialRow.hidden = true;
    // Shown instead of an answer bubble while waiting for a 'relay.ack.none' turn's real answer (a later
    // voicechat.say push): not a message bubble, just a status line, since there is no reply text yet to show one
    // with. workingStatusTaskId is null while hidden, otherwise the taskId (possibly '') it is waiting on.
    let workingStatusTaskId = null;
    const workingStatusRow = h('div', 'vc-working-status', tp('Claude is working…'));
    workingStatusRow.hidden = true;
    function showWorkingStatus(taskId) {
      workingStatusTaskId = taskId || '';
      workingStatusRow.hidden = false;
      requestAnimationFrame(() => { msgList.scrollTop = msgList.scrollHeight; });
    }
    function hideWorkingStatus() {
      if (workingStatusTaskId === null) return;
      workingStatusTaskId = null;
      workingStatusRow.hidden = true;
    }
    const mic = h('button', 'vc-mic', tp('Hold to talk'));
    mic.type = 'button';
    const clearBtn = h('button', 'vc-clear', tp('Clear chat'));
    clearBtn.type = 'button';
    const chatBar = h('div', 'vc-bar', mic, clearBtn);

    const chatView = h('div', 'vc-chat-view', modeBar, modeNote, msgList, workingStatusRow, partialRow, chatBar);

    // --- settings view -----------------------------------------------------
    const backBtn = h('button', 'vc-back', tp('Back'));
    backBtn.type = 'button';
    const sttHeading = h('div', 'vc-section-title', tp('Speech to text'));
    const sttList = h('div', 'vc-engine-list');
    const ttsHeading = h('div', 'vc-section-title', tp('Text to speech'));
    const ttsList = h('div', 'vc-engine-list');
    const license = h('div', 'vc-license',
      `${tp('Model license: BigScience Open RAIL-M')} — https://huggingface.co/Supertone/supertonic-2`);

    // --- sample-voice STT test -------------------------------------------
    const testHeading = h('div', 'vc-section-title', tp('Test dictation with sample voices'));
    const testNote = h('div', 'vc-test-note', tp('Test the speech-to-text engine you picked without a microphone, using 5 Korean sample sentences.'));
    const testRunBtn = h('button', 'vc-test-run', tp('Run test'));
    testRunBtn.type = 'button';
    const testStopBtn = h('button', 'vc-test-stop', tp('Stop test'));
    testStopBtn.type = 'button';
    testStopBtn.hidden = true;
    const testBar = h('div', 'vc-test-bar', testRunBtn, testStopBtn);
    const testStatus = h('div', 'vc-test-status', '');
    testStatus.hidden = true;
    const testResults = h('div', 'vc-test-results');
    const testSection = h('div', 'vc-test-section', testHeading, testNote, testBar, testStatus, testResults);

    // Devices with no microphone (e.g. the emulator used to test this) can't hold-to-talk; typing
    // text here drives the same sendToAgent() path as a finished STT turn, for testing only.
    const testInput = h('input', 'vc-test-input');
    testInput.type = 'text';
    testInput.placeholder = tp('Send a typed message (testing only)');
    const testSendBtn = h('button', 'vc-test-send', tp('Send message'));
    testSendBtn.type = 'button';
    const testSendBar = h('div', 'vc-test-send-bar', testInput, testSendBtn);
    function sendTypedMessage() {
      const text = testInput.value.trim();
      if (!text || !hasBridge()) return;
      testInput.value = '';
      turnStart = performance.now();
      sendToAgent(text, 'typed_test');
    }
    testSendBtn.addEventListener('click', () => { haptic(); sendTypedMessage(); });
    testInput.addEventListener('keydown', (e) => { if (e.key === 'Enter') { e.preventDefault(); sendTypedMessage(); } });

    const settingsView = h('div', 'vc-settings-view', backBtn, sttHeading, sttList, testSection, testSendBar, ttsHeading, ttsList, license);
    settingsView.hidden = true;

    let testRunning = false;
    let testStopRequested = false;
    let testSession = 0;

    function renderTestRow(entry) {
      const row = h('div', 'vc-test-row');
      row.append(h('div', 'vc-test-file', entry.file));
      row.append(h('div', 'vc-test-original', `${tp('Original')}: ${entry.text}`));
      row.append(h('div', 'vc-test-transcribed', `${tp('Transcribed')}: ${entry.transcribed ?? '…'}`));
      if (entry.ms != null) row.append(h('div', 'vc-test-ms', formatSeconds(entry.ms)));
      if (entry.matched != null) row.append(h('div', entry.matched ? 'vc-test-match' : 'vc-test-mismatch', entry.matched ? tp('Match') : tp('Mismatch')));
      if (entry.error) row.append(h('div', 'vc-test-error', entry.error));
      return row;
    }

    function renderTestRows(rows) {
      testResults.replaceChildren(...rows.map(renderTestRow));
    }

    function logTestTurn(entry, answer, sttMs, error) {
      native('voiceLogAppend', JSON.stringify({
        at: new Date().toISOString(),
        sttEngine: engines.selected?.stt || '',
        ttsEngine: '',
        sttMs: sttMs || 0,
        chatMs: 0,
        ttsFirstSoundMs: 0,
        totalMs: 0,
        question: `[test] ${entry.text}`,
        answer: answer || '',
        error: error || '',
      }));
    }

    function feedOneAsset(entry) {
      return new Promise((resolve) => {
        const sessionId = ++sttSessionCounter;
        testSession = sessionId;
        const startedAt = performance.now();
        voiceSttHandlers.set(sessionId, (r) => {
          if (r.kind === 'final' || r.kind === 'error') {
            voiceSttHandlers.delete(sessionId);
            if (testSession === sessionId) testSession = 0;
            const ms = Number(r.ms) || Math.round(performance.now() - startedAt);
            const text = String(r.text || '');
            const error = r.kind === 'error' ? (r.error || '') : '';
            logTestTurn(entry, text, ms, error);
            resolve({ text, ms, error });
          }
        });
        const started = native('voiceSttFeedAsset', sessionId, entry.file);
        if (started !== true) {
          voiceSttHandlers.delete(sessionId);
          testSession = 0;
          resolve({ text: '', ms: 0, error: tp('Could not reach the computer.') });
        }
      });
    }

    async function runVoiceTest() {
      if (testRunning) return;
      if (!hasBridge()) return;
      if (engines.selected?.stt === 'android_builtin') {
        testStatus.hidden = false;
        testStatus.textContent = tp('This engine does not support file-based testing; test it with the microphone instead.');
        return;
      }
      testRunning = true;
      testStopRequested = false;
      testRunBtn.disabled = true;
      testStopBtn.hidden = false;
      testStatus.hidden = false;
      const sentences = await loadVoiceTestSentences();
      const rows = sentences.map((s) => ({ file: s.file, text: s.text, transcribed: null, ms: null, matched: null, error: '' }));
      renderTestRows(rows);
      for (let i = 0; i < rows.length; i++) {
        if (testStopRequested) break;
        testStatus.textContent = tpv('Testing {n}/5…', { n: i + 1 });
        const result = await feedOneAsset(rows[i]);
        rows[i].transcribed = result.text;
        rows[i].ms = result.ms;
        rows[i].matched = result.error ? null : result.text.trim() === rows[i].text.trim();
        rows[i].error = result.error;
        renderTestRows(rows);
      }
      testRunning = false;
      testRunBtn.disabled = false;
      testStopBtn.hidden = true;
      testStatus.hidden = true;
    }

    testRunBtn.addEventListener('click', () => { haptic(); runVoiceTest(); });
    testStopBtn.addEventListener('click', () => {
      haptic();
      testStopRequested = true;
      if (testSession) { native('voiceSttCancel', testSession); voiceSttHandlers.delete(testSession); testSession = 0; }
    });

    box.append(head, notReady, chatView, settingsView);

    const visible = () => alive && !idle() && !box.closest('.stack-item:not(.active)');

    function micLabel() {
      switch (micPhase) {
        case 'listening': return tp('Listening…');
        case 'transcribing': return tp('Transcribing…');
        case 'thinking': return tp('Thinking…');
        case 'speaking': return tp('Reading the answer…');
        default: return tp('Hold to talk');
      }
    }
    function setMicPhase(phase) {
      micPhase = phase;
      mic.textContent = micLabel();
      mic.classList.toggle('vc-mic-active', phase === 'listening');
      mic.classList.toggle('vc-mic-busy', phase === 'transcribing' || phase === 'thinking' || phase === 'speaking');
    }

    function engineLabel(kind, id) {
      const list = kind === 'tts' ? engines.tts : engines.stt;
      const found = (list || []).find((e) => e.id === id);
      return found ? found.label : (id || '-');
    }

    function renderCurrent() {
      const sttSel = engines.selected?.stt;
      const ttsSel = engines.selected?.tts;
      head.querySelector('.vc-current').textContent = sttSel || ttsSel
        ? `${engineLabel('stt', sttSel)} · ${engineLabel('tts', ttsSel)}`
        : '';
    }

    const PUSH_KIND_LABEL = { question: tp('Question'), progress: tp('Progress'), done: tp('Done'), error: tp('Error') };
    function renderMessages() {
      msgList.replaceChildren(...messages.map((m) => {
        const bubble = h('div', 'vc-bubble', h('div', 'vc-bubble-who', m.role === 'user' ? tp('You') : tp('AI')),
          h('div', 'vc-bubble-text', m.content));
        if (m.source === 'push') {
          const tagLabel = PUSH_KIND_LABEL[m.pushKind] || '';
          if (tagLabel) bubble.append(h('div', 'vc-bubble-tag' + (m.pushKind === 'error' ? ' vc-bubble-tag-error' : ''), tagLabel));
          if (m.raw) {
            const rawBtn = h('button', 'vc-raw-toggle', m.showRaw ? tp('Hide original') : tp('Show original'));
            rawBtn.type = 'button';
            rawBtn.addEventListener('click', () => { haptic(); m.showRaw = !m.showRaw; renderMessages(); });
            bubble.append(rawBtn);
            if (m.showRaw) bubble.append(h('div', 'vc-bubble-raw', m.raw));
          }
        }
        if (m.error) bubble.append(h('div', 'vc-bubble-error', m.error));
        if (m.timings) {
          const ti = m.timings;
          bubble.append(h('div', 'vc-timings',
            `${tp('STT')} ${formatSeconds(ti.sttMs)} · ${tp('AI reply')} ${formatSeconds(ti.chatMs)} · `
            + `${tp('TTS first sound')} ${formatSeconds(ti.ttsFirstSoundMs)} · ${tp('Total')} ${formatSeconds(ti.totalMs)} · `
            + `${tp('STT engine')} ${ti.sttEngine || '-'} · ${tp('TTS engine')} ${ti.ttsEngine || '-'}`));
        }
        return h('div', 'vc-row vc-row-' + m.role, bubble);
      }));
      // A push-driven update (no user gesture in the same tick) can read scrollHeight before the WebView's layout
      // pass has grown it for the just-added bubble, leaving the newest message scrolled out of view. One rAF
      // after the browser's own layout/paint makes scrollHeight current.
      requestAnimationFrame(() => { msgList.scrollTop = msgList.scrollHeight; });
    }

    function logTurn(entry) {
      native('voiceLogAppend', JSON.stringify(entry));
    }

    function endTurn(assistantMsg, { sttEngine, ttsEngine, ttsFirstSoundMs, chatMs, error }) {
      if (error) hideWorkingStatus();
      const totalMs = turnStart ? Math.round(performance.now() - turnStart) : null;
      if (assistantMsg) {
        assistantMsg.timings = { sttMs, chatMs, ttsFirstSoundMs, totalMs, sttEngine, ttsEngine };
      }
      renderMessages();
      logTurn({
        at: new Date().toISOString(),
        sttEngine: sttEngine || '',
        ttsEngine: ttsEngine || '',
        sttMs: sttMs || 0,
        chatMs: chatMs || 0,
        ttsFirstSoundMs: ttsFirstSoundMs || 0,
        totalMs: totalMs || 0,
        question: assistantMsg ? (messages[messages.length - 2]?.content || '') : '',
        answer: assistantMsg ? assistantMsg.content : '',
        error: error || '',
      });
      turnStart = 0;
      sttMs = null;
      sttEngineId = null;
      setMicPhase('idle');
      pumpSayQueue();
    }

    // Reads the next queued "voicechat.say" push, if any, once it is actually this widget's turn: not while
    // recording or already reading something (micPhase !== 'idle'), and not while the app is backgrounded or this
    // card is not the one on screen (visible() === false) — called again from update()'s tick and from the end of
    // every turn, so a wait that was not ready yet is retried without the caller having to know when it ends.
    function pumpSayQueue() {
      if (!sayQueue.length) return;
      if (micPhase !== 'idle') { logEvent('say_wait', { reason: 'busy', micPhase, queued: sayQueue.length }); return; }
      if (!visible()) { logEvent('say_wait', { reason: idle() ? 'app_paused' : 'page_hidden', queued: sayQueue.length }); return; }
      const msg = sayQueue.shift();
      logEvent('say_speak', { taskId: msg.taskId, kind: msg.pushKind, chars: msg.content.length });
      if (msg.pushKind === 'error') haptic();
      turnStart = performance.now();
      speak(msg, msg.content, null);
    }

    function onSay(item) {
      if (!alive) return;
      if (workingStatusTaskId !== null && item.taskId === workingStatusTaskId) hideWorkingStatus();
      logEvent('say_received', { taskId: item.taskId, kind: item.kind, chars: item.say.length });
      const msg = { role: 'assistant', content: item.say, source: 'push', raw: item.raw, pushKind: item.kind, taskId: item.taskId };
      messages.push(msg);
      renderMessages();
      sayQueue.push(msg);
      pumpSayQueue();
    }
    voiceChatSayReceivers.add(onSay);

    function speak(answerMsg, text, sttEngine) {
      const chatMs = answerMsg.timings?.chatMs ?? null;
      if (typeof Android === 'undefined' || typeof Android.voiceSpeak !== 'function') {
        endTurn(answerMsg, { sttEngine, ttsEngine: engines.selected?.tts, chatMs });
        return;
      }
      const utteranceId = ++ttsUtteranceCounter;
      pendingUtteranceId = utteranceId;
      let ttsFirstSoundMs = null;
      setMicPhase('speaking');
      const clean = filterForSpeech(text);
      const playbackStart = performance.now();
      ttsPlaybackStart = playbackStart;
      logEvent('tts_start', { utteranceId, ttsEngine: engines.selected?.tts || '', chars: (clean || text).length });
      // The phone's TTS engine (AndroidTtsEngine.speak) reports no end at all if it never gets to finish — this is
      // the self-cleanup floor for that case, sized to the text (roughly how long reading it aloud can take) with a
      // generous margin, not to how fast any one engine actually speaks.
      const timeoutMs = Math.min(90_000, Math.max(10_000, (clean || text).length * 350));
      ttsTimeoutHandle = setTimeout(() => {
        if (pendingUtteranceId !== utteranceId) return;
        const playbackMs = Math.round(performance.now() - playbackStart);
        logEvent('tts_timeout', { utteranceId, playbackMs });
        native('voiceSpeakStop');
        voiceTtsHandlers.delete(utteranceId);
        pendingUtteranceId = 0;
        ttsTimeoutHandle = 0;
        setMicPhase('idle');
        turnStart = 0;
        sttMs = null;
        sttEngineId = null;
      }, timeoutMs);
      voiceTtsHandlers.set(utteranceId, (r) => {
        if (!alive) return;
        if (r.msToFirstSound != null) ttsFirstSoundMs = Number(r.msToFirstSound) || 0;
        if (r.kind === 'done' || r.kind === 'error') {
          voiceTtsHandlers.delete(utteranceId);
          if (pendingUtteranceId === utteranceId) pendingUtteranceId = 0;
          if (ttsTimeoutHandle) { clearTimeout(ttsTimeoutHandle); ttsTimeoutHandle = 0; }
          const playbackMs = Math.round(performance.now() - playbackStart);
          if (r.kind === 'error') {
            logEvent('tts_error', { utteranceId, ttsEngine: r.engineId || engines.selected?.tts || '', error: r.error || '', playbackMs });
          } else {
            logEvent('tts_end', { utteranceId, ttsEngine: r.engineId || engines.selected?.tts || '', ttsFirstSoundMs, playbackMs });
          }
          endTurn(answerMsg, { sttEngine, ttsEngine: r.engineId || engines.selected?.tts, ttsFirstSoundMs, chatMs, error: r.kind === 'error' ? (r.error || '') : '' });
        }
      });
      const started = native('voiceSpeak', utteranceId, clean || text);
      if (started !== true) {
        voiceTtsHandlers.delete(utteranceId);
        pendingUtteranceId = 0;
        if (ttsTimeoutHandle) { clearTimeout(ttsTimeoutHandle); ttsTimeoutHandle = 0; }
        logEvent('tts_error', { utteranceId, ttsEngine: engines.selected?.tts || '', error: 'voiceSpeak bridge call failed', playbackMs: 0 });
        endTurn(answerMsg, { sttEngine, ttsEngine: engines.selected?.tts, chatMs });
      }
    }

    function sendToAgent(text, sttEngine) {
      const userMsg = { role: 'user', content: text };
      messages.push(userMsg);
      renderMessages();

      const history = messages
        .slice(0, -1)
        .slice(-MAX_HISTORY_TURNS)
        .map((m) => ({ role: m.role, text: m.content }));

      setMicPhase('thinking');
      const requestId = ++chatRequestCounter;
      const mode = voiceChatMode;
      const path = voiceModePath(mode);
      const chatStart = performance.now();
      const body = JSON.stringify({ text, history, sttEngine: sttEngine || '', ttsEngine: engines.selected?.tts || '' });
      logEvent('chat_sent', { requestId, chars: text.length, historyTurns: history.length, sttEngine: sttEngine || '', mode });
      if (mode === 'relay') logEvent('relay_sent', { requestId, chars: text.length });
      function noteConnection(reached) {
        if (!reached && !voiceChatWasOffline) { voiceChatWasOffline = true; logEvent('connection_lost', { requestId }); }
        else if (reached && voiceChatWasOffline) { voiceChatWasOffline = false; logEvent('connection_restored', { requestId }); }
      }
      voiceChatHandlers.set(requestId, (r) => {
        if (!alive) return;
        let parsed = null;
        try { parsed = JSON.parse(r.body || ''); } catch (_) {}
        const chatMs = Number.isFinite(Number(parsed?.elapsedMs)) ? Number(parsed.elapsedMs) : null;
        if (!r.status) {
          noteConnection(false);
          const errorText = tp('Could not reach the computer.');
          logEvent('chat_result', { requestId, ok: false, status: 0, error: errorText, reply: '', chatMs: r.ms || 0 });
          const answerMsg = { role: 'assistant', content: '', error: errorText };
          messages.push(answerMsg);
          renderMessages();
          endTurn(answerMsg, { sttEngine, ttsEngine: engines.selected?.tts, chatMs, error: errorText });
        } else if (r.status === 503 && parsed?.error === 'offline') {
          // AgentLink.request() on the phone side made up this reply itself (no USB, no Wi-Fi route answered);
          // the agent process was never actually reached, unlike every other non-2xx status below.
          noteConnection(false);
          const errorText = tp('Could not reach the computer.');
          logEvent('chat_result', { requestId, ok: false, status: r.status, error: errorText, reply: '', chatMs });
          const answerMsg = { role: 'assistant', content: '', error: errorText };
          messages.push(answerMsg);
          renderMessages();
          endTurn(answerMsg, { sttEngine, ttsEngine: engines.selected?.tts, chatMs, error: errorText });
        } else if (r.status < 200 || r.status >= 300) {
          noteConnection(true);
          const errorText = relayErrorText(parsed?.error) || parsed?.error || tp('The computer reported an error.');
          logEvent('chat_result', { requestId, ok: false, status: r.status, error: errorText, reply: '', chatMs });
          const answerMsg = { role: 'assistant', content: '', error: errorText };
          messages.push(answerMsg);
          renderMessages();
          endTurn(answerMsg, { sttEngine, ttsEngine: engines.selected?.tts, chatMs, error: errorText });
        } else if (typeof parsed?.reply !== 'string' || !parsed.reply.trim()) {
          noteConnection(true);
          const errorText = tp('Could not understand the computer\'s reply.');
          logEvent('chat_result', { requestId, ok: false, status: r.status, error: errorText, reply: '', chatMs });
          const answerMsg = { role: 'assistant', content: '', error: errorText };
          messages.push(answerMsg);
          renderMessages();
          endTurn(answerMsg, { sttEngine, ttsEngine: engines.selected?.tts, chatMs, error: errorText });
        } else {
          noteConnection(true);
          logEvent('chat_result', { requestId, ok: true, status: r.status, error: '', reply: parsed.reply.trim(), chatMs, model: parsed.model || '', taskId: parsed.taskId || '' });
          if (mode === 'relay' && parsed.ackKey === 'relay.ack.none') {
            logEvent('relay_ack_silent', { requestId, taskId: parsed.taskId || '' });
            showWorkingStatus(parsed.taskId || '');
            endTurn(null, { sttEngine, ttsEngine: engines.selected?.tts, chatMs });
            return;
          }
          const ackText = mode === 'relay' ? relayAckText(parsed.ackKey) : null;
          const answerMsg = { role: 'assistant', content: ackText || parsed.reply.trim() };
          messages.push(answerMsg);
          answerMsg.timings = { chatMs };
          renderMessages();
          speak(answerMsg, answerMsg.content, sttEngine);
        }
      });
      const accepted = native('postVoiceChat', requestId, path, body, CHAT_TIMEOUT_MS);
      if (accepted !== true) {
        voiceChatHandlers.delete(requestId);
        noteConnection(false);
        const errorText = tp('Could not reach the computer.');
        logEvent('chat_result', { requestId, ok: false, status: 0, error: errorText, reply: '', chatMs: 0 });
        const answerMsg = { role: 'assistant', content: '', error: errorText };
        messages.push(answerMsg);
        renderMessages();
        endTurn(answerMsg, { sttEngine, ttsEngine: engines.selected?.tts, chatMs: 0, error: errorText });
      }
    }

    function onSttEvent(r) {
      if (!alive) return;
      const kind = r.kind;
      if (kind === 'started') {
        setMicPhase('listening');
        partialText = '';
        partialRow.hidden = true;
      } else if (kind === 'partial') {
        partialText = String(r.text || '');
        partialRow.textContent = partialText;
        partialRow.hidden = !partialText;
      } else if (kind === 'final') {
        voiceSttHandlers.delete(sttSession);
        sttSession = 0;
        partialRow.hidden = true;
        const text = String(r.text || '').trim();
        sttMs = Number(r.ms) || null;
        sttEngineId = r.engineId || engines.selected?.stt || null;
        logEvent('stt_result', { sttEngine: sttEngineId || '', sttMs: sttMs || 0, text });
        if (!text) { setMicPhase('idle'); turnStart = 0; return; }
        sendToAgent(text, sttEngineId);
      } else if (kind === 'error') {
        voiceSttHandlers.delete(sttSession);
        sttSession = 0;
        partialRow.hidden = true;
        logEvent('stt_error', { sttEngine: engines.selected?.stt || '', error: r.error || '' });
        setMicPhase('idle');
        turnStart = 0;
      }
    }

    let recordStart = 0;
    mic.addEventListener('pointerdown', (e) => {
      haptic();
      e.preventDefault();
      if (!hasBridge() || micDown || sttSession) return;
      micDown = true;
      const sessionId = ++sttSessionCounter;
      turnStart = performance.now();
      recordStart = turnStart;
      const started = native('voiceSttStart', sessionId);
      if (started !== true) { micDown = false; turnStart = 0; return; }
      sttSession = sessionId;
      voiceSttHandlers.set(sessionId, onSttEvent);
      setMicPhase('listening');
      logEvent('record_start', { sttEngine: engines.selected?.stt || '' });
    });
    function releaseMic() {
      if (!micDown) return;
      micDown = false;
      logEvent('record_end', { recordMs: recordStart ? Math.round(performance.now() - recordStart) : 0 });
      if (sttSession) {
        setMicPhase('transcribing');
        native('voiceSttStop', sttSession);
      }
    }
    mic.addEventListener('pointerup', releaseMic);
    mic.addEventListener('pointercancel', releaseMic);
    mic.addEventListener('pointerleave', releaseMic);

    clearBtn.addEventListener('click', () => {
      haptic();
      messages.length = 0;
      renderMessages();
    });

    // --- settings ------------------------------------------------------
    function rowFor(kind, entry) {
      const key = `${kind}:${entry.id}`;
      const dl = downloadState.get(key);
      const downloading = dl?.state === 'downloading';
      const downloaded = downloading ? false : entry.downloaded;
      const isSelected = engines.selected?.[kind] === entry.id;

      const info = h('div', 'vc-engine-info',
        h('div', 'vc-engine-name', entry.label + (isSelected ? ' ✓' : '')));
      if (!entry.needsDownload) {
        info.append(h('div', 'vc-engine-state', tp('No download needed')));
      } else {
        info.append(h('div', 'vc-engine-size', formatBytes(entry.bytes)));
        let stateText = tp('Not downloaded');
        if (downloading) stateText = tpv('Downloading {n}%', { n: dl.totalBytes ? Math.round((dl.receivedBytes / dl.totalBytes) * 100) : 0 });
        else if (downloaded) stateText = tp('Downloaded');
        if (stateText) info.append(h('div', 'vc-engine-state', stateText));
      }
      if (downloading) {
        const pct = dl.totalBytes ? Math.min(100, Math.round((dl.receivedBytes / dl.totalBytes) * 100)) : 0;
        info.append(h('div', 'vc-progress', h('div', 'vc-progress-bar')));
        info.lastChild.firstChild.style.width = pct + '%';
        info.append(h('div', 'vc-engine-bytes', `${formatBytes(dl.receivedBytes)} / ${formatBytes(dl.totalBytes)}`));
      }
      if (!entry.available && entry.unavailableReason) info.append(h('div', 'vc-unavailable', entry.unavailableReason));

      const actions = h('div', 'vc-engine-actions');
      const selectBtn = h('button', 'vc-pick', tp('Select'));
      selectBtn.type = 'button';
      selectBtn.disabled = !entry.available || (entry.needsDownload && !downloaded) || isSelected;
      selectBtn.addEventListener('click', () => {
        haptic();
        if (native('voiceSelect', kind, entry.id) === true) refreshEngines();
      });
      actions.append(selectBtn);
      if (entry.needsDownload) {
        if (downloading) {
          const cancelBtn = h('button', 'vc-cancel', tp('Cancel'));
          cancelBtn.type = 'button';
          cancelBtn.addEventListener('click', () => { haptic(); native('voiceDownloadCancel', kind, entry.id); });
          actions.append(cancelBtn);
        } else if (!downloaded) {
          const dlBtn = h('button', 'vc-dl', tp('Download'));
          dlBtn.type = 'button';
          dlBtn.disabled = !entry.available;
          dlBtn.addEventListener('click', () => {
            haptic();
            downloadState.set(key, { state: 'downloading', receivedBytes: 0, totalBytes: entry.bytes });
            logEvent('model_load_start', { kind, id: entry.id, bytes: entry.bytes });
            native('voiceDownload', kind, entry.id);
            renderSettings();
          });
          actions.append(dlBtn);
        } else {
          const delBtn = h('button', 'vc-del', tp('Delete'));
          delBtn.type = 'button';
          delBtn.addEventListener('click', () => { haptic(); native('voiceDelete', kind, entry.id); refreshEngines(); });
          actions.append(delBtn);
        }
      }

      const row = h('div', 'vc-engine-row' + (entry.available ? '' : ' vc-engine-unavailable'), info, actions);
      return row;
    }

    function renderSettings() {
      sttList.replaceChildren(...(engines.stt || []).map((e) => rowFor('stt', e)));
      ttsList.replaceChildren(...(engines.tts || []).map((e) => rowFor('tts', e)));
    }

    function refreshEngines() {
      if (!hasBridge()) return;
      const raw = native('voiceEngines');
      if (!raw) return;
      try { engines = JSON.parse(raw); } catch (_) { return; }
      engines.stt = engines.stt || [];
      engines.tts = engines.tts || [];
      engines.selected = engines.selected || {};
      renderCurrent();
      renderSettings();
    }

    voiceModelHandlers.add((r) => {
      if (!alive) return;
      const key = `${r.kind}:${r.id}`;
      if (r.state === 'downloading') {
        downloadState.set(key, { state: 'downloading', receivedBytes: Number(r.receivedBytes) || 0, totalBytes: Number(r.totalBytes) || 0 });
        renderSettings();
      } else {
        if (r.state === 'error') logEvent('model_load_error', { kind: r.kind, id: r.id, error: r.error || '' });
        else if (r.state === 'done') logEvent('model_load_end', { kind: r.kind, id: r.id });
        downloadState.delete(key);
        refreshEngines();
      }
    });

    settingsToggle.addEventListener('click', () => {
      haptic();
      view = 'settings';
      chatView.hidden = true;
      settingsView.hidden = false;
      refreshEngines();
    });
    backBtn.addEventListener('click', () => {
      haptic();
      view = 'chat';
      settingsView.hidden = true;
      chatView.hidden = false;
      // A push received while this tab was hidden scrolled against a zero-height container (display:none
      // reports scrollHeight 0), so the scroll position never actually advanced. Now that the chat is visible
      // again with its real layout, redo it so the latest message isn't left looking "lost" above the fold.
      requestAnimationFrame(() => { msgList.scrollTop = msgList.scrollHeight; });
    });

    if (hasBridge()) refreshEngines();

    return {
      update() {
        notReady.hidden = hasBridge();
        renderModeButtons();
        if (!visible()) {
          const reason = idle() ? 'app_paused' : 'page_hidden';
          if (sttSession) {
            logEvent('stt_cancelled', { reason });
            native('voiceSttCancel', sttSession); voiceSttHandlers.delete(sttSession); sttSession = 0; micDown = false;
          }
          if (pendingUtteranceId) {
            const playbackMs = ttsPlaybackStart ? Math.round(performance.now() - ttsPlaybackStart) : 0;
            logEvent('tts_stopped', { utteranceId: pendingUtteranceId, reason, playbackMs });
            if (ttsTimeoutHandle) { clearTimeout(ttsTimeoutHandle); ttsTimeoutHandle = 0; }
            native('voiceSpeakStop'); voiceTtsHandlers.delete(pendingUtteranceId); pendingUtteranceId = 0;
          }
          if (micPhase !== 'idle') { setMicPhase('idle'); turnStart = 0; sttMs = null; sttEngineId = null; }
          if (testRunning) { testStopRequested = true; if (testSession) { native('voiceSttCancel', testSession); voiceSttHandlers.delete(testSession); testSession = 0; } }
        } else {
          // Came back (app resumed / this card shown again) or just sitting idle: a queued "voicechat.say" that
          // was waiting for exactly this can now be read.
          pumpSayQueue();
        }
      },
      destroy() {
        alive = false;
        voiceChatSayReceivers.delete(onSay);
        if (sttSession) { native('voiceSttCancel', sttSession); voiceSttHandlers.delete(sttSession); sttSession = 0; }
        if (pendingUtteranceId) { native('voiceSpeakStop'); voiceTtsHandlers.delete(pendingUtteranceId); pendingUtteranceId = 0; }
        if (ttsTimeoutHandle) { clearTimeout(ttsTimeoutHandle); ttsTimeoutHandle = 0; }
        if (testRunning) { testStopRequested = true; if (testSession) { native('voiceSttCancel', testSession); voiceSttHandlers.delete(testSession); testSession = 0; } }
      },
    };
  },
};
