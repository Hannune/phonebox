import { h, haptic, tp, tpv, api, store, API, PANEL_HEADERS, openHistory, pushWidgetBack, popWidgetBack, bridge } from '../main.js';
import { W } from '../registry.js';

// POST /api/chat only ever returns an ack; the real reply arrives later over the "chat.say" push/backfill
// path (see pushChatSay below), so this timeout only needs to cover a few seconds. It's kept at 60s anyway:
// back when it was 20s (2026-12-23), it raced an older voice-desk server that held a reply open for up to
// VOICE_DESK_HOLD_SECONDS (25s), and three real replies that took 27, 30, and 56 seconds got cut off early
// with a "couldn't reach the computer" error. The server side was fixed (2026-12-24: it acks immediately
// now), but the app can still talk to an older server, so the phone keeps enough slack to never time out
// before the server would anyway — as long as nothing disconnects, the reply always arrives, ack or push.
const POST_TIMEOUT_MS = 60_000;

// The panel's native proxy (MainActivity.shouldInterceptRequest) cannot carry a POST body across to the agent —
// Android's WebResourceRequest gives it no access to one — so, like every other panel POST in this app, the
// arguments go in the query string instead.
async function postQuery(path, params, timeoutMs = POST_TIMEOUT_MS) {
  const ctl = new AbortController();
  const timer = setTimeout(() => ctl.abort(), timeoutMs);
  try {
    const q = new URLSearchParams(params || {}).toString();
    const r = await fetch(API + path + (q ? '?' + q : ''), {
      method: 'POST',
      signal: ctl.signal,
      cache: 'no-store',
      headers: { ...PANEL_HEADERS, 'X-PhoneBox-Timeout': String(timeoutMs) },
    });
    const ct = r.headers.get('content-type') || '';
    const data = ct.includes('json') ? await r.json() : null;
    if (!r.ok) throw Object.assign(new Error('HTTP ' + r.status), { status: r.status, data });
    return data;
  } finally { clearTimeout(timer); }
}

function newRequestId() {
  try { if (crypto?.randomUUID) return crypto.randomUUID(); } catch (_) {}
  return 'r' + Date.now().toString(36) + Math.random().toString(36).slice(2);
}

// --- "chat.say" events (the agent's own later answer, and a task button's run finishing) -------------------
// Mirrors voice-chat.js's pushVoiceChatSay()/fetchVoiceChatSayBackfill(): main.js's handleEvent() calls
// pushChatSay() straight from the push/poll stream, and every mounted 'typed-chat' *and* 'task-buttons' widget
// instance registers a receiver with subscribeChatSay() below. Kept separate from voice-chat's own say queue
// (ChatSayStore.cs on the agent side is its own store) so neither path's history mixes into the other's.
const CHAT_SAY_RECENT_STATE_KEY = 'chatSayRecentState';
const CHAT_SAY_PENDING_STATE_KEY = 'chatSayPending';
const CHAT_SAY_PENDING_MAX = 50;
const CHAT_SAY_PENDING_MAX_AGE_MS = 24 * 60 * 60 * 1000;

let maxChatSaySeq = 0;
const seenChatSaySeqs = new Set();
let chatSayPending = []; // { item, seq, at }, oldest first
let chatSayStateLoaded = false;

function loadChatSayState() {
  if (chatSayStateLoaded) return;
  chatSayStateLoaded = true;
  const saved = store.get(CHAT_SAY_RECENT_STATE_KEY, null);
  if (saved && typeof saved === 'object') {
    maxChatSaySeq = Number(saved.maxChatSaySeq) || 0;
    for (const seq of saved.seenChatSaySeqs || []) seenChatSaySeqs.add(Number(seq));
  }
  const savedPending = store.get(CHAT_SAY_PENDING_STATE_KEY, null);
  if (Array.isArray(savedPending)) {
    const cutoff = Date.now() - CHAT_SAY_PENDING_MAX_AGE_MS;
    chatSayPending = savedPending
      .filter((p) => p && p.item && p.item.say && Number(p.at) >= cutoff)
      .slice(-CHAT_SAY_PENDING_MAX);
  }
}
function persistChatSayRecentState() {
  store.set(CHAT_SAY_RECENT_STATE_KEY, { maxChatSaySeq, seenChatSaySeqs: [...seenChatSaySeqs] });
}
function persistChatSayPending() {
  store.set(CHAT_SAY_PENDING_STATE_KEY, chatSayPending);
}
function markChatSayDelivered(seq) {
  if (!seq) return;
  seenChatSaySeqs.add(seq);
  if (seenChatSaySeqs.size > 200) seenChatSaySeqs.delete(seenChatSaySeqs.values().next().value);
  if (seq > maxChatSaySeq) maxChatSaySeq = seq;
  persistChatSayRecentState();
}
function chatSayAlreadyHandled(seq) {
  if (!seq) return false;
  if (seenChatSaySeqs.has(seq)) return true;
  return chatSayPending.some((p) => p.seq === seq);
}

const chatSayReceivers = new Set();
function flushChatSayPending() {
  loadChatSayState();
  if (!chatSayPending.length || !chatSayReceivers.size) return;
  const items = chatSayPending;
  chatSayPending = [];
  persistChatSayPending();
  for (const p of items) {
    for (const fn of [...chatSayReceivers]) fn(p.item);
    markChatSayDelivered(p.seq);
  }
}
/** Registers a receiver for every "chat.say" item (both kind "chat" and kind "task"); returns an unsubscribe
 *  function. Replays anything that arrived with no receiver mounted, oldest first, right away. */
export function subscribeChatSay(fn) {
  chatSayReceivers.add(fn);
  flushChatSayPending();
  return () => chatSayReceivers.delete(fn);
}
/** Called by main.js's handleEvent() for the "chat.say" push kind. */
export function pushChatSay(data) {
  loadChatSayState();
  const item = {
    say: String(data?.say || ''),
    kind: String(data?.kind || ''),
    taskKey: data?.taskKey != null ? String(data.taskKey) : '',
    ok: data?.ok !== false,
    workspace: data?.workspace != null ? String(data.workspace) : '',
  };
  if (!item.say) return;
  const seq = Number(data?.sayRecentSeq) || 0;
  if (chatSayAlreadyHandled(seq)) return;
  if (chatSayReceivers.size) {
    for (const fn of [...chatSayReceivers]) fn(item);
    markChatSayDelivered(seq);
  } else {
    chatSayPending.push({ item, seq, at: Date.now() });
    if (chatSayPending.length > CHAT_SAY_PENDING_MAX) chatSayPending = chatSayPending.slice(-CHAT_SAY_PENDING_MAX);
    persistChatSayPending();
  }
}
/** Backfill for whatever pushChatSay() missed while no 'typed-chat'/'task-buttons' widget was mounted long
 *  enough — called from this widget's create() on mount, same reasoning as voice-chat.js's own backfill call. */
export async function fetchChatSayBackfill() {
  loadChatSayState();
  let r;
  try { r = await api('/chat/say/recent?since=' + maxChatSaySeq); } catch (_) { return; }
  for (const item of r?.items || []) pushChatSay(item);
}

// --- Attachments (2026-12-25): forwards each of MainActivity.kt's (ChatAttachmentBridge.kt)
// window.onChatAttachment events straight to whichever typed-chat is mounted right now — the native side
// does the actual work (file picking, camera, the OkHttp upload), this side only receives status and draws
// it. Picking several files at once fires the event more than once.
const chatAttachReceivers = new Set();
window.onChatAttachment = (r) => { for (const fn of [...chatAttachReceivers]) fn(r || {}); };

const ATTACH_MAX_COUNT = 10;
const ATTACH_MAX_BYTES = 100 * 1024 * 1024;

function formatAttachSize(bytes) {
  const n = Number(bytes) || 0;
  if (n < 1024) return n + ' B';
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' KB';
  return (n / (1024 * 1024)).toFixed(1) + ' MB';
}

// --- task name lookup, for labelling a "kind: task" reply with which button sent it -------------------------
let tasksCache = null;
let tasksCacheAt = 0;
const TASKS_CACHE_MS = 5000;
async function taskLabel(taskKey) {
  const id = String(taskKey || '').replace(/^task:/, '');
  if (!id) return '';
  if (!tasksCache || Date.now() - tasksCacheAt > TASKS_CACHE_MS) {
    try {
      const r = await api('/tasks', 'GET', 5000);
      tasksCache = Array.isArray(r?.items) ? r.items : [];
      tasksCacheAt = Date.now();
    } catch (_) { return ''; }
  }
  return tasksCache.find((t) => String(t.id) === id)?.name || '';
}

// /api/chat's JSON "error" is one of these short machine codes (see agent/Program.cs's /api/chat and
// TaskChatRelay.PostAsync, which folds every other HTTP failure — including voice-desk's own 4xx/5xx — into
// "relay_unreachable"); anything not in this map is an engine-only message ("engine must be …") that the
// user never sees in practice, so it is shown as-is rather than guessing a translation for it.
const CHAT_ERROR_MESSAGE = {
  relay_unreachable: () => tp('Could not reach the computer.'),
  relay_disabled: () => tp('Chat is turned off on the computer.'),
  relay_bad_answer: () => tp('The computer sent back something unexpected.'),
};

// --- answer text: a small, safe markdown subset (**bold**, `code`, [text](url) shown as just its text, and
// "- "/"* " lists) rendered as real DOM nodes — never via innerHTML, so nothing in a reply can run as HTML. ---
function appendInline(into, text) {
  const re = /\*\*([^*]+)\*\*|`([^`]+)`|\[([^\]]+)\]\([^)]*\)/g;
  let last = 0, m;
  while ((m = re.exec(text))) {
    if (m.index > last) into.append(text.slice(last, m.index));
    if (m[1] != null) into.append(h('strong', null, m[1]));
    else if (m[2] != null) into.append(h('code', null, m[2]));
    else if (m[3] != null) into.append(m[3]);
    last = re.lastIndex;
  }
  if (last < text.length) into.append(text.slice(last));
}
function renderAnswerText(text) {
  const frag = document.createDocumentFragment();
  const lines = String(text).split('\n');
  let list = null;
  for (const line of lines) {
    const bullet = /^\s*[-*]\s+(.+)$/.exec(line);
    if (bullet) {
      if (!list) { list = h('ul', 'tcw-md-list'); frag.append(list); }
      const li = document.createElement('li');
      appendInline(li, bullet[1]);
      list.append(li);
      continue;
    }
    list = null;
    if (line.trim() === '') continue;
    const p = h('div', 'tcw-md-line');
    appendInline(p, line);
    frag.append(p);
  }
  return frag;
}

const ENGINE_KEY = 'typedChatEngine';
const ENGINES = ['gemma', 'claude'];
const ENGINE_LABEL = { gemma: () => tp('Gemma'), claude: () => tp('Claude') };

// Picking a Claude-side workspace. The server (its own workspaces endpoint) reads the real folders, so there's
// no fixed list here; these are just friendlier names for whichever roots a deployment happens to use (matching
// the server's own label config, by the same names). The default matches what used to be hardcoded.
const WORKSPACE_KEY = 'typedChatWorkspace';
const DEFAULT_WORKSPACE = '/home/me/work';
const ROOT_LABELS = {
  '/home/me/work': 'Work',
  '/home/me/personal': 'Personal',
  '/home/me/personal-tools': 'Personal tools',
};
const RECENT_WORKSPACES_KEY = 'typedChatRecentWorkspaces';
const PINNED_WORKSPACES_KEY = 'typedChatPinnedWorkspaces';
const UNREAD_WORKSPACES_KEY = 'typedChatUnreadWorkspaces';
const RECENT_WORKSPACES_MAX = 8;

function workspaceLabel(path) {
  if (!path) return tp('Working folder');
  if (ROOT_LABELS[path]) return ROOT_LABELS[path];
  const base = path.replace(/\/+$/, '').split('/').pop();
  return base || path;
}
function pushRecentWorkspace(path) {
  const list = store.get(RECENT_WORKSPACES_KEY, []).filter((p) => p !== path);
  list.unshift(path);
  store.set(RECENT_WORKSPACES_KEY, list.slice(0, RECENT_WORKSPACES_MAX));
}
function pinnedWorkspaces() { return store.get(PINNED_WORKSPACES_KEY, []); }
function togglePinnedWorkspace(path) {
  const list = pinnedWorkspaces();
  const i = list.indexOf(path);
  if (i >= 0) list.splice(i, 1); else list.unshift(path);
  store.set(PINNED_WORKSPACES_KEY, list);
}
function unreadWorkspaces() { return store.get(UNREAD_WORKSPACES_KEY, {}); }
function markWorkspaceUnread(path) {
  const map = unreadWorkspaces();
  map[path] = true;
  store.set(UNREAD_WORKSPACES_KEY, map);
}
function clearWorkspaceUnread(path) {
  const map = unreadWorkspaces();
  if (!map[path]) return;
  delete map[path];
  store.set(UNREAD_WORKSPACES_KEY, map);
}

// Conversation history is kept separately per engine/workspace (survives closing and reopening the screen;
// localStorage, on-device only). Gemma has no workspace, so it's keyed by engine name alone; Claude is keyed
// by workspace path, to match the server's own chat-session.json, which continues a session on the same
// basis (per workspace, its "c" entries).
const MESSAGES_KEY_PREFIX = 'typedChatMessages:';
const MESSAGES_MAX = 200;
function conversationKeyFor(engine, workspace) { return engine === 'claude' ? 'claude:' + workspace : engine; }
function loadMessagesFor(key) {
  const saved = store.get(MESSAGES_KEY_PREFIX + key, null);
  return Array.isArray(saved) ? saved : [];
}
function saveMessagesFor(key, messages) {
  store.set(MESSAGES_KEY_PREFIX + key, messages.filter((m) => !m.pending).slice(-MESSAGES_MAX));
}
/** Drops the oldest still-waiting bubble for this conversation (the server already answered, late or on another
 *  folder) and returns it, or null if there was none. */
function takePendingFrom(messages) {
  const i = messages.findIndex((m) => m.pending);
  if (i < 0) return null;
  return messages.splice(i, 1)[0];
}

W['typed-chat'] = {
  needs: [],
  create(box, { o }) {
    let engine = store.get(ENGINE_KEY, 'gemma');
    if (!ENGINES.includes(engine)) engine = 'gemma';

    let workspace = store.get(WORKSPACE_KEY, DEFAULT_WORKSPACE);
    let pendingNewSession = false;

    const conversationKey = () => conversationKeyFor(engine, workspace);
    const loadMessages = () => loadMessagesFor(conversationKey());
    const saveMessages = () => saveMessagesFor(conversationKey(), messages);

    // The global floating History button (index.html #apHistBtn) sits at a fixed screen position that a tall chat
    // bubble can scroll under and cover (shots/165_chat.png, 2026-12-25). This page keeps its own copy in the normal
    // document flow instead, and hides the floating one (style.css body.on-typed-chat-page) so there is only ever
    // one place for it to be, never both competing for the same corner.
    const histBtn = h('button', 'tcw-hist', tp('History'));
    histBtn.type = 'button';
    histBtn.addEventListener('click', () => { haptic(); openHistory(); });
    const head = h('div', 'w-head', h('span', 's-label', o.title || tp('Chat')), histBtn);
    const engineBar = h('div', 'tcw-engines');
    const engineBtns = ENGINES.map((id) => {
      const b = h('button', 'tcw-engine-btn', ENGINE_LABEL[id]());
      b.type = 'button';
      b.addEventListener('click', () => {
        haptic();
        if (engine === id) return;
        engine = id;
        store.set(ENGINE_KEY, id);
        renderEngines();
        renderWorkspaceBar();
        clearPendingAttachments(); // switching engines clears any pending attachment (attachments are Claude-only)
        messages = loadMessages();
        renderMessages();
      });
      return b;
    });
    engineBar.append(...engineBtns);
    function renderEngines() {
      engineBtns.forEach((b, i) => b.classList.toggle('on', ENGINES[i] === engine));
    }
    renderEngines();

    // --- Picking Claude's working folder: one button showing the current path, plus a folder-picker panel ---
    const workspaceBar = h('div', 'tcw-wsbar');
    const workspacePathBtn = h('button', 'tcw-wspath');
    workspacePathBtn.type = 'button';
    const newChatBtn = h('button', 'tcw-newchat', tp('New chat'));
    newChatBtn.type = 'button';
    workspaceBar.append(workspacePathBtn, newChatBtn);

    const unreadBanner = h('button', 'tcw-unread-banner');
    unreadBanner.type = 'button';
    unreadBanner.hidden = true;

    function renderWorkspaceBar() {
      workspaceBar.hidden = engine !== 'claude';
      unreadBanner.hidden = unreadBanner.hidden || engine !== 'claude';
      if (engine !== 'claude') return;
      workspacePathBtn.replaceChildren(
        h('div', 'tcw-wspath-label', workspaceLabel(workspace)),
        h('div', 'tcw-wspath-full', workspace),
      );
    }
    renderWorkspaceBar();

    function renderUnreadBanner() {
      const map = unreadWorkspaces();
      const paths = Object.keys(map).filter((p) => p !== workspace);
      if (!paths.length || engine !== 'claude') { unreadBanner.hidden = true; return; }
      unreadBanner.hidden = false;
      unreadBanner.textContent = paths.length === 1
        ? tpv('New answer in {name}', { name: workspaceLabel(paths[0]) })
        : tpv('New answers in {count} other folders', { count: paths.length });
      unreadBanner.dataset.jump = paths[0];
    }
    unreadBanner.addEventListener('click', () => {
      const jump = unreadBanner.dataset.jump;
      if (!jump) return;
      haptic();
      switchWorkspace(jump);
    });

    // --- Folder-picker panel: collapsed by default, opens when workspacePathBtn is pressed --------------
    const picker = h('div', 'tcw-picker');
    picker.hidden = true;
    const pickerTabs = h('div', 'tcw-picker-tabs');
    const TABS = [['browse', () => tp('Browse')], ['recent', () => tp('Recent')], ['pinned', () => tp('Pinned')]];
    let pickerTab = 'browse';
    const pickerTabBtns = TABS.map(([id, label]) => {
      const b = h('button', 'tcw-picker-tab', label());
      b.type = 'button';
      b.addEventListener('click', () => { haptic(); pickerTab = id; renderPickerTabs(); refreshPicker(); });
      return b;
    });
    pickerTabs.append(...pickerTabBtns);
    function renderPickerTabs() {
      pickerTabBtns.forEach((b, i) => b.classList.toggle('on', TABS[i][0] === pickerTab));
    }
    renderPickerTabs();

    const pickerCrumbs = h('div', 'tcw-picker-crumbs');
    const pickerSearch = document.createElement('input');
    pickerSearch.className = 'tcw-picker-search';
    pickerSearch.type = 'text';
    pickerSearch.placeholder = tp('Find a folder…');
    const pickerList = h('div', 'tcw-picker-list');
    const pickerHereBtn = h('button', 'tcw-picker-here', tp('Choose this folder'));
    pickerHereBtn.type = 'button';
    picker.append(pickerTabs, pickerCrumbs, pickerSearch, pickerList, pickerHereBtn);

    let browsePath = ''; // '' = the three roots; anything else looks just below that folder
    let browseChildren = [];
    let browseLoadToken = 0;

    function crumbsFor(path) {
      if (!path) return [];
      const root = Object.keys(ROOT_LABELS).find((r) => path === r || path.startsWith(r + '/'));
      if (!root) return [{ label: path, path }];
      const crumbs = [{ label: ROOT_LABELS[root], path: root }];
      const rest = path.slice(root.length).replace(/^\/+/, '');
      if (!rest) return crumbs;
      let acc = root;
      for (const part of rest.split('/')) {
        acc += '/' + part;
        crumbs.push({ label: part, path: acc });
      }
      return crumbs;
    }

    async function loadBrowse(path) {
      const token = ++browseLoadToken;
      pickerList.replaceChildren(h('div', 'tcw-picker-empty', tp('Loading…')));
      let r;
      try {
        r = await api('/chat/workspaces' + (path ? '?path=' + encodeURIComponent(path) : ''), 'GET', 8000);
      } catch (_) {
        if (token === browseLoadToken) pickerList.replaceChildren(h('div', 'tcw-picker-empty', tp('Could not reach the computer.')));
        return;
      }
      if (token !== browseLoadToken) return;
      browsePath = path;
      browseChildren = Array.isArray(r?.items) ? r.items : [];
      renderCrumbs();
      renderPickerList();
    }
    function renderCrumbs() {
      pickerCrumbs.replaceChildren(...crumbsFor(browsePath).map((c, i, arr) => {
        const b = h('button', 'tcw-crumb' + (i === arr.length - 1 ? ' on' : ''), c.label);
        b.type = 'button';
        b.addEventListener('click', () => { haptic(); loadBrowse(c.path); });
        return b;
      }));
      pickerHereBtn.hidden = !browsePath;
      pickerHereBtn.onclick = () => { haptic(); selectWorkspace(browsePath); };
    }
    function pinStar(path, onToggle) {
      const pinned = pinnedWorkspaces().includes(path);
      const star = h('button', 'tcw-pin' + (pinned ? ' on' : ''), pinned ? '★' : '☆');
      star.type = 'button';
      star.addEventListener('click', (e) => {
        e.stopPropagation();
        haptic();
        togglePinnedWorkspace(path);
        onToggle();
      });
      return star;
    }
    function renderPickerList() {
      const filter = pickerSearch.value.trim().toLowerCase();
      if (pickerTab === 'recent' || pickerTab === 'pinned') {
        const paths = pickerTab === 'recent' ? store.get(RECENT_WORKSPACES_KEY, []) : pinnedWorkspaces();
        const filtered = paths.filter((p) => !filter || p.toLowerCase().includes(filter));
        pickerSearch.hidden = false;
        pickerCrumbs.hidden = true;
        pickerHereBtn.hidden = true;
        if (!filtered.length) { pickerList.replaceChildren(h('div', 'tcw-picker-empty', tp('Nothing here yet.'))); return; }
        pickerList.replaceChildren(...filtered.map((p) => {
          const row = h('button', 'tcw-picker-row', h('span', 'tcw-picker-row-name', workspaceLabel(p)), h('span', 'tcw-picker-row-path', p));
          row.type = 'button';
          row.prepend(pinStar(p, renderPickerList));
          row.addEventListener('click', () => { haptic(); selectWorkspace(p); });
          return row;
        }));
        return;
      }
      pickerSearch.hidden = false;
      pickerCrumbs.hidden = false;
      pickerHereBtn.hidden = !browsePath;
      const filtered = browseChildren.filter((c) => !filter || c.name.toLowerCase().includes(filter));
      if (!filtered.length) { pickerList.replaceChildren(h('div', 'tcw-picker-empty', tp('No folders here.'))); return; }
      pickerList.replaceChildren(...filtered.map((c) => {
        const row = h('button', 'tcw-picker-row', h('span', 'tcw-picker-row-name', c.name));
        row.type = 'button';
        row.prepend(pinStar(c.path, renderPickerList));
        row.addEventListener('click', () => { haptic(); loadBrowse(c.path); });
        return row;
      }));
    }
    pickerSearch.addEventListener('input', renderPickerList);

    function refreshPicker() {
      pickerSearch.value = '';
      if (pickerTab === 'browse') loadBrowse(browsePath); else renderPickerList();
    }

    function openPicker() {
      haptic();
      picker.hidden = false;
      pickerTab = 'browse';
      renderPickerTabs();
      // Starts browsing at the depth of the chosen folder (that folder's own siblings — the three roots if it's a root).
      const crumbs = crumbsFor(workspace);
      loadBrowse(crumbs.length > 1 ? crumbs[crumbs.length - 2].path : '');
      pushWidgetBack(backPicker);
    }
    function closePicker() { picker.hidden = true; popWidgetBack(backPicker); }
    // Back on the picker (2026-12-25): a tab other than Browse goes back to Browse, an inner folder goes up one
    // crumb, and the root (or Recent/Pinned with nothing to step out of) closes the picker.
    function backPicker() {
      if (pickerTab !== 'browse') { pickerTab = 'browse'; renderPickerTabs(); refreshPicker(); return; }
      if (browsePath) { const crumbs = crumbsFor(browsePath); loadBrowse(crumbs.length > 1 ? crumbs[crumbs.length - 2].path : ''); return; }
      closePicker();
    }
    workspacePathBtn.addEventListener('click', () => { picker.hidden ? openPicker() : closePicker(); });

    function switchWorkspace(path) {
      workspace = path;
      store.set(WORKSPACE_KEY, path);
      clearWorkspaceUnread(path);
      renderWorkspaceBar();
      renderUnreadBanner();
      clearPendingAttachments(); // switching folders clears any pending attachment so it doesn't end up in a different conversation
      messages = loadMessages();
      renderMessages();
    }
    function selectWorkspace(path) {
      if (!path) return;
      switchWorkspace(path);
      pushRecentWorkspace(path);
      closePicker();
    }

    newChatBtn.addEventListener('click', () => {
      haptic();
      pendingNewSession = true;
      clearPendingAttachments();
      messages = [];
      saveMessages();
      renderMessages();
    });

    const msgList = h('div', 'tcw-msgs');

    // --- Attachments (Claude side only, 2026-12-25): a clip button -> pick photo / take photo / pick file
    // menu, and below it a preview row before sending (name/size or status, remove, retry on failure). ------
    let attachments = []; // { localId, name, size, status: 'uploading' | 'done' | 'error', id, reason }

    const attachBtn = h('button', 'tcw-attach-btn', '📎');
    attachBtn.type = 'button';
    attachBtn.title = tp('Attach');
    const attachMenu = h('div', 'tcw-attach-menu');
    attachMenu.hidden = true;
    const attachPickPhotosBtn = h('button', 'tcw-attach-menu-btn', tp('Choose photos'));
    const attachTakePhotoBtn = h('button', 'tcw-attach-menu-btn', tp('Take photo'));
    const attachPickFilesBtn = h('button', 'tcw-attach-menu-btn', tp('Choose files'));
    [attachPickPhotosBtn, attachTakePhotoBtn, attachPickFilesBtn].forEach((b) => { b.type = 'button'; });
    attachMenu.append(attachPickPhotosBtn, attachTakePhotoBtn, attachPickFilesBtn);
    const attachList = h('div', 'tcw-attach-list');
    const attachStatus = h('div', 'tcw-attach-disabled');
    attachStatus.hidden = true;
    // When Gemma is selected, say that attachments aren't available — just hiding attachBtn wouldn't
    // explain why, so there's a one-line note instead.
    const attachGemmaHint = h('div', 'tcw-attach-disabled', tp('Attachments are only available with Claude.'));

    function remainingAttachSlots() { return Math.max(0, ATTACH_MAX_COUNT - attachments.length); }

    let attachStatusTimer = null;
    function showAttachStatus(text) {
      attachStatus.hidden = false;
      attachStatus.textContent = text;
      clearTimeout(attachStatusTimer);
      attachStatusTimer = setTimeout(() => { attachStatus.hidden = true; }, 4000);
    }

    function closeAttachMenu() { if (!attachMenu.hidden) { attachMenu.hidden = true; popWidgetBack(backAttachMenu); } }
    function openAttachMenu() {
      haptic();
      attachMenu.hidden = false;
      pushWidgetBack(backAttachMenu);
    }
    function backAttachMenu() { closeAttachMenu(); }
    attachBtn.addEventListener('click', () => {
      if (!bridge?.chatAttachPickFiles) { showAttachStatus(tp('This screen does not support attachments.')); return; }
      attachMenu.hidden ? openAttachMenu() : closeAttachMenu();
    });

    function forgetAttachment(localId) { try { bridge?.chatAttachForget?.(localId); } catch (_) {} }
    function removeAttachment(localId) {
      forgetAttachment(localId);
      attachments = attachments.filter((a) => a.localId !== localId);
      renderAttachList();
    }
    function retryAttachment(localId) {
      haptic();
      const a = attachments.find((aa) => aa.localId === localId);
      if (a) { a.status = 'uploading'; a.reason = undefined; renderAttachList(); }
      bridge?.chatAttachRetry?.(localId);
    }
    function attachRow(a) {
      const row = h('div', 'tcw-attach-row' + (a.status === 'error' ? ' bad' : ''));
      row.append(h('span', 'tcw-attach-name', a.name));
      const stateText = a.status === 'uploading' ? tp('Uploading…')
        : a.status === 'done' ? formatAttachSize(a.size) : tp('Failed');
      row.append(h('span', 'tcw-attach-meta', stateText));
      if (a.status === 'error') {
        const retry = h('button', 'tcw-retry', tp('Try again'));
        retry.type = 'button';
        retry.addEventListener('click', () => retryAttachment(a.localId));
        row.append(retry);
      }
      const remove = h('button', 'tcw-attach-remove', '✕');
      remove.type = 'button';
      remove.addEventListener('click', () => { haptic(); removeAttachment(a.localId); });
      row.append(remove);
      return row;
    }
    function renderAttachList() {
      attachList.replaceChildren(...attachments.map(attachRow));
      renderAttachUi();
    }
    function renderAttachUi() {
      const enabled = engine === 'claude';
      attachBtn.hidden = !enabled;
      attachList.hidden = !enabled || !attachments.length;
      attachGemmaHint.hidden = enabled;
      if (!enabled) { attachMenu.hidden = true; attachStatus.hidden = true; }
    }
    renderAttachUi();
    // Switching folders or pressing "New chat" clears any pending attachment so it doesn't end up in a different conversation.
    function clearPendingAttachments() {
      attachments.forEach((a) => forgetAttachment(a.localId));
      attachments = [];
      renderAttachList();
    }

    function onChatAttachmentEvent(r) {
      const event = r?.event || '';
      const localId = r?.localId || '';
      if (event === 'limit') { showAttachStatus(tpv('You can attach up to {max} files; {skipped} were left out.', { max: ATTACH_MAX_COUNT, skipped: r.skipped || 0 })); return; }
      if (event === 'pick-failed') { showAttachStatus(tp('Could not pick an attachment.')); return; }
      if (event === 'picked') {
        attachments.push({ localId, name: r.name || '', size: Number(r.size) || 0, status: 'uploading' });
        renderAttachList();
        return;
      }
      if (!localId) return;
      let a = attachments.find((aa) => aa.localId === localId);
      if (event === 'rejected') {
        if (!a) { a = { localId, name: r.name || '', size: Number(r.size) || 0, status: 'error' }; attachments.push(a); }
        a.status = 'error'; a.reason = r.reason || 'too-big';
        showAttachStatus(tpv('{name} is larger than {max}MB and was not uploaded.', { name: a.name, max: ATTACH_MAX_BYTES / (1024 * 1024) }));
        renderAttachList();
        return;
      }
      if (!a) return;
      if (event === 'uploading') { a.size = Number(r.size) || a.size; renderAttachList(); return; }
      if (event === 'done') { a.status = 'done'; a.id = r.id; a.name = r.name || a.name; a.size = Number(r.size) || a.size; renderAttachList(); return; }
      if (event === 'error') { a.status = 'error'; a.reason = r.reason || 'failed'; renderAttachList(); return; }
    }
    attachPickPhotosBtn.addEventListener('click', () => {
      haptic(); closeAttachMenu();
      const n = remainingAttachSlots();
      if (!n) { showAttachStatus(tpv('You can attach up to {max} files.', { max: ATTACH_MAX_COUNT })); return; }
      bridge.chatAttachPickPhotos(n);
    });
    attachTakePhotoBtn.addEventListener('click', () => {
      haptic(); closeAttachMenu();
      if (!remainingAttachSlots()) { showAttachStatus(tpv('You can attach up to {max} files.', { max: ATTACH_MAX_COUNT })); return; }
      bridge.chatAttachTakePhoto();
    });
    attachPickFilesBtn.addEventListener('click', () => {
      haptic(); closeAttachMenu();
      const n = remainingAttachSlots();
      if (!n) { showAttachStatus(tpv('You can attach up to {max} files.', { max: ATTACH_MAX_COUNT })); return; }
      bridge.chatAttachPickFiles(n);
    });

    const input = document.createElement('textarea');
    input.className = 'tcw-input';
    input.rows = 1;
    input.placeholder = tp('Type a message…');
    const sendBtn = h('button', 'tcw-send', tp('Send'));
    sendBtn.type = 'button';
    const bar = h('div', 'tcw-bar', attachBtn, input, sendBtn);

    box.append(head, engineBar, workspaceBar, unreadBanner, picker, msgList, attachList, attachStatus, attachGemmaHint, attachMenu, bar);

    let messages = loadMessages(); // { role: 'user' | 'assistant', text, label, ok, pending, requestId }

    function bubbleFor(m) {
      const bubble = h('div', 'tcw-bubble ' + m.role + (m.ok === false ? ' bad' : '') + (m.pending ? ' pending' : ''));
      if (m.label) bubble.append(h('div', 'tcw-label', m.label));
      if (m.text) {
        const textEl = h('div', 'tcw-text');
        if (m.role === 'assistant' && !m.pending) textEl.append(renderAnswerText(m.text));
        else textEl.append(m.text);
        bubble.append(textEl);
      }
      if (m.attachments?.length) {
        bubble.append(h('div', 'tcw-attach-list', ...m.attachments.map((a) =>
          h('div', 'tcw-attach-row', h('span', 'tcw-attach-name', a.name), h('span', 'tcw-attach-meta', formatAttachSize(a.size))))));
      }
      if (m.role === 'assistant' && !m.pending && m.text) {
        const copyBtn = h('button', 'tcw-copy', '⧉');
        copyBtn.type = 'button';
        copyBtn.title = tp('Copy');
        copyBtn.addEventListener('click', async () => {
          haptic();
          try { await navigator.clipboard.writeText(m.text); } catch (_) {}
        });
        bubble.append(copyBtn);
      }
      if (m.role === 'user' && m.ok === false) {
        const retryBtn = h('button', 'tcw-retry', tp('Try again'));
        retryBtn.type = 'button';
        retryBtn.addEventListener('click', () => { haptic(); send(m.text, m.requestId); });
        bubble.append(retryBtn);
      }
      return bubble;
    }

    function renderMessages() {
      msgList.replaceChildren(...messages.map(bubbleFor));
      msgList.scrollTop = msgList.scrollHeight;
      saveMessages();
    }

    async function send(retryText, retryRequestId) {
      const text = retryText != null ? retryText : input.value.trim();
      // Sends files with no text too — if an attachment has finished uploading (done), it sends even with an empty message.
      const doneAttachments = retryText == null && engine === 'claude' ? attachments.filter((a) => a.status === 'done') : [];
      if (!text && !doneAttachments.length) return;
      if (retryText == null && engine === 'claude' && attachments.some((a) => a.status === 'uploading')) {
        showAttachStatus(tp('Wait for the attachment to finish uploading.'));
        return;
      }
      haptic();
      // Sending with the folder picker still open would hide the reply behind a narrowed chat area — close it the moment a message is sent so the chat area is full width.
      closePicker();
      const requestId = retryRequestId || newRequestId();
      if (retryText == null) {
        input.value = '';
        autosize();
        messages.push({
          role: 'user', text, requestId,
          attachments: doneAttachments.length ? doneAttachments.map((a) => ({ name: a.name, size: a.size })) : undefined,
        });
        clearPendingAttachments();
      } else {
        // Retry: clears the failure mark on that user bubble (resetting ok) instead of stacking a new one.
        const m = messages.find((mm) => mm.requestId === requestId);
        if (m) m.ok = undefined;
        // Clears the failure bubble for this same request (before 2026-12-25 it stayed even after a
        // successful retry) — if it fails again, the catch block stacks a new one with the new reason.
        messages = messages.filter((mm) => !(mm.role === 'assistant' && mm.ok === false && mm.requestId === requestId));
      }
      const useNewSession = pendingNewSession;
      pendingNewSession = false;
      if (engine === 'claude') messages.push({ role: 'assistant', pending: true, text: tp('Working…') });
      renderMessages();
      sendBtn.disabled = true;
      try {
        const params = engine === 'claude'
          ? {
            text, engine, workspace, requestId, ...(useNewSession ? { newSession: '1' } : {}),
            ...(doneAttachments.length ? { attachmentIds: doneAttachments.map((a) => a.id).join(',') } : {}),
          }
          : { text, engine, requestId };
        let r;
        try {
          r = await postQuery('/chat', params);
        } catch (error) {
          // An older server may not know workspace/requestId (and just ignore them) or may reject the
          // call outright (400) — fall back to retrying the same request without those fields so the
          // conversation doesn't just stop.
          if (engine === 'claude' && error?.status === 400) {
            r = await postQuery('/chat', { text, engine });
          } else {
            throw error;
          }
        }
        if (engine === 'gemma') {
          if (r?.ack) messages.push({ role: 'assistant', text: String(r.ack) });
        }
        // claude: the ack only means "got it"; the real reply arrives later through onChatSay — keep the pending bubble as is.
        renderMessages();
      } catch (error) {
        takePendingFrom(messages);
        const reason = error?.data?.error;
        const m = messages.find((mm) => mm.requestId === requestId);
        if (m) m.ok = false;
        const reasonText = reason && CHAT_ERROR_MESSAGE[reason] ? CHAT_ERROR_MESSAGE[reason]() : reason ? String(reason) : tp('Could not reach the computer.');
        messages.push({ role: 'assistant', text: reasonText, ok: false, requestId });
        renderMessages();
      } finally {
        sendBtn.disabled = false;
      }
    }
    function autosize() {
      input.style.height = 'auto';
      input.style.height = Math.min(input.scrollHeight, 120) + 'px';
    }
    input.addEventListener('input', autosize);
    sendBtn.addEventListener('click', () => send());
    input.addEventListener('keydown', (e) => {
      if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); send(); }
    });

    async function onChatSay(item) {
      if (item.kind === 'task') {
        const label = await taskLabel(item.taskKey);
        messages.push({ role: 'assistant', text: item.say, ok: item.ok, label: label ? tpv('Task: {name}', { name: label }) : '' });
        renderMessages();
        return;
      }
      const itemWorkspace = item.workspace || workspace;
      const key = conversationKeyFor('claude', itemWorkspace);
      if (engine === 'claude' && itemWorkspace === workspace) {
        takePendingFrom(messages);
        messages.push({ role: 'assistant', text: item.say, ok: item.ok });
        renderMessages();
        return;
      }
      // Not the conversation currently open — write straight into that folder's own storage and just
      // mark it unread (2026-12-25: a late reply after switching folders needs to land in its original conversation).
      const other = loadMessagesFor(key);
      takePendingFrom(other);
      other.push({ role: 'assistant', text: item.say, ok: item.ok });
      saveMessagesFor(key, other);
      markWorkspaceUnread(itemWorkspace);
      renderUnreadBanner();
    }
    renderMessages(); // restores the conversation saved for this engine/workspace
    renderUnreadBanner();
    const unsubscribe = subscribeChatSay((item) => { onChatSay(item); });
    fetchChatSayBackfill();
    chatAttachReceivers.add(onChatAttachmentEvent);

    return {
      destroy() {
        unsubscribe();
        chatAttachReceivers.delete(onChatAttachmentEvent);
        popWidgetBack(backPicker);
        popWidgetBack(backAttachMenu);
      },
    };
  },
};
