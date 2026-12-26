import { h, haptic, idle, tp, api, API, PANEL_HEADERS } from '../main.js';
import { W } from '../registry.js';
import { subscribeChatSay } from './typed-chat.js';
import { workspaceLabel, openFolderPicker } from './folder-picker.js';

const POLL_MS = 4000;
const POST_TIMEOUT_MS = 10_000;
const HOLD_MS = 500;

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

const taskKeyOf = (id) => 'task:' + id;

W['task-buttons'] = {
  needs: ['tick'],
  create(box, { o }) {
    const head = h('div', 'w-head', h('span', 's-label', o.title || tp('Tasks')));
    const addBtn = h('button', 'tbw-add', '+');
    addBtn.type = 'button';
    addBtn.setAttribute('aria-label', tp('Add a task'));
    head.append(addBtn);
    const list = h('div', 'tbw-list');
    const errRow = h('div', 'tbw-err');
    errRow.hidden = true;
    box.append(head, list, errRow);

    let tasks = [];
    // Task ids this phone has greyed out since it asked the computer to run them; cleared either by the
    // matching chat.say (kind "task") reply or by the next /tasks read reporting the task no longer running.
    const running = new Set();
    // When we (this phone) last changed a task's own running flag by hand, below — a fast task's chat.say
    // reply can clear it before a /tasks read sent just before that reply arrives back with its now-stale
    // "still running". Without this, load() below re-greys the button from that stale read right after the
    // reply had already cleared it, and it then stays grey until a later, non-stale read happens to come in.
    const runningChangedAt = new Map();
    function setRunning(id, isRunning) {
      if (isRunning) running.add(id); else running.delete(id);
      runningChangedAt.set(id, Date.now());
    }
    let lastPoll = 0;
    let loading = false;

    async function load() {
      if (loading) return;
      loading = true;
      const pollStartedAt = Date.now();
      try {
        const r = await api('/tasks', 'GET', 5000);
        tasks = Array.isArray(r?.items) ? r.items : [];
        for (const task of tasks) {
          if ((runningChangedAt.get(task.id) || 0) > pollStartedAt) continue; // a newer local change wins
          if (task.running) running.add(task.id);
          else running.delete(task.id);
        }
        errRow.hidden = true;
        render();
      } catch (_) {
        errRow.textContent = tp('Could not reach the computer.');
        errRow.hidden = false;
      } finally {
        loading = false;
      }
    }

    function render() {
      if (!tasks.length) {
        list.replaceChildren(h('div', 'tbw-empty', tp('No task buttons yet. Tap + above to add one.')));
        return;
      }
      list.replaceChildren(...tasks.map((task) => {
        const b = h('button', 'tbw-btn');
        b.append(h('span', 'tbw-btn-label', task.name || task.id));
        b.type = 'button';
        b.dataset.id = task.id;
        b.classList.toggle('busy', running.has(task.id));
        bindTap(b, task);
        return b;
      }));
    }

    async function runTask(task, b) {
      if (running.has(task.id)) return; // already greyed out: a second tap must not fire a second request
      haptic();
      setRunning(task.id, true);
      b.classList.add('busy');
      try {
        // {ok:false,error:"running"} (someone else already started it) keeps this grey, same as a success:
        // either way a run is in flight and only its own chat.say reply or the next /tasks read ends it. Any
        // other {ok:false,...} (e.g. "relay_disabled") means the agent never started one — Program.cs unlocks
        // it server-side in that case too, so un-grey right away instead of waiting for a reply that won't come.
        const r = await postQuery('/tasks/run', { id: task.id });
        if (r?.ok === false && r.error !== 'running') {
          setRunning(task.id, false);
          b.classList.remove('busy');
        }
      } catch (_) {
        // unreachable or timed out: stay grey until the next /tasks read corrects it
      }
    }

    function clearRunningByTaskKey(taskKey) {
      if (!taskKey.startsWith(taskKeyOf(''))) return;
      const id = taskKey.slice(taskKeyOf('').length);
      if (!running.has(id)) return;
      setRunning(id, false);
      render();
    }

    const unsubscribeChatSay = subscribeChatSay((item) => {
      if (item.kind === 'task' && item.taskKey) clearRunningByTaskKey(item.taskKey);
    });

    // --- hold-to-edit ---------------------------------------------------------
    function bindTap(b, task) {
      let timer = 0, held = false;
      b.addEventListener('pointerdown', (e) => {
        if (e.pointerType === 'mouse' && e.button !== 0) return;
        held = false;
        timer = setTimeout(() => { held = true; timer = 0; haptic(); openActions(task); }, HOLD_MS);
      });
      const cancel = () => { if (timer) { clearTimeout(timer); timer = 0; } };
      for (const ev of ['pointerup', 'pointercancel', 'pointerleave']) b.addEventListener(ev, cancel);
      b.addEventListener('contextmenu', (e) => e.preventDefault());
      b.addEventListener('click', () => { if (held) { held = false; return; } runTask(task, b); });
    }

    // --- add / edit form --------------------------------------------------------
    function openForm(existing) {
      const wrap = h('div', 'tbw-modal');
      wrap.onclick = (e) => { if (e.target === wrap) wrap.remove(); };
      const nameInput = document.createElement('input');
      nameInput.className = 'tbw-input';
      nameInput.placeholder = tp('Name');
      nameInput.value = existing?.name || '';
      const promptInput = document.createElement('input');
      promptInput.className = 'tbw-input';
      promptInput.placeholder = tp('Sentence to run');
      promptInput.value = existing?.prompt || '';
      // A button showing the chosen folder, rather than a text field to type a path from memory: opens the
      // same folder-picker typed-chat uses (folder-picker.js), so the choice is always one of the folders
      // the agent is actually configured to work in.
      let workspace = existing?.workspace || '';
      const workspaceBtn = h('button', 'tbw-input tbw-workspace-btn');
      workspaceBtn.type = 'button';
      function renderWorkspaceBtn() {
        workspaceBtn.textContent = workspace ? workspaceLabel(workspace) : tp('Choose a folder\u2026');
      }
      renderWorkspaceBtn();
      workspaceBtn.onclick = () => {
        haptic();
        openFolderPicker({
          current: workspace,
          onChoose: (path) => { workspace = path; renderWorkspaceBtn(); },
        });
      };
      const cancel = h('button', 'tbw-btn2', tp('Cancel'));
      cancel.type = 'button';
      cancel.onclick = () => wrap.remove();
      const save = h('button', 'tbw-btn2 primary', tp('Save'));
      save.type = 'button';
      save.onclick = async () => {
        const name = nameInput.value.trim();
        const prompt = promptInput.value.trim();
        if (!name || !prompt) return;
        save.disabled = true;
        try {
          if (existing) await postQuery('/tasks/update', { id: existing.id, name, prompt, workspace });
          else await postQuery('/tasks', { name, prompt, workspace });
          wrap.remove();
          load();
        } catch (_) {
          save.disabled = false;
        }
      };
      const actions = h('div', 'tbw-actions', cancel, save);
      const card = h('div', 'tbw-card', nameInput, promptInput, workspaceBtn, actions);
      wrap.append(card);
      document.body.append(wrap);
      nameInput.focus();
    }

    // --- long-press action sheet: edit / delete (delete asks once more) --------
    function openActions(task) {
      const wrap = h('div', 'tbw-modal');
      wrap.onclick = (e) => { if (e.target === wrap) wrap.remove(); };
      const editBtn = h('button', 'tbw-btn2', tp('Edit'));
      editBtn.type = 'button';
      editBtn.onclick = () => { wrap.remove(); openForm(task); };
      const delBtn = h('button', 'tbw-btn2 danger', tp('Delete'));
      delBtn.type = 'button';
      delBtn.onclick = () => {
        delBtn.textContent = tp('Really delete?');
        delBtn.onclick = async () => {
          delBtn.disabled = true;
          try {
            const r = await postQuery('/tasks/delete', { id: task.id });
            if (r?.ok === false) {
              // "running" (TaskButtons.Delete refuses while it is running): nothing else is a 200 with ok:false here
              delBtn.textContent = tp('Still running — try again later.');
              delBtn.disabled = false;
              return;
            }
            wrap.remove();
            load();
          } catch (_) {
            delBtn.disabled = false;
          }
        };
      };
      const cancel = h('button', 'tbw-btn2', tp('Cancel'));
      cancel.type = 'button';
      cancel.onclick = () => wrap.remove();
      const card = h('div', 'tbw-card', h('div', 'tbw-sheet-title', task.name || task.id), editBtn, delBtn, cancel);
      wrap.append(card);
      document.body.append(wrap);
    }

    addBtn.addEventListener('click', () => { haptic(); openForm(null); });

    load();
    lastPoll = Date.now();
    return {
      update() {
        if (idle() || Date.now() - lastPoll < POLL_MS) return;
        lastPoll = Date.now();
        load();
      },
      destroy() { unsubscribeChatSay(); },
    };
  },
};
