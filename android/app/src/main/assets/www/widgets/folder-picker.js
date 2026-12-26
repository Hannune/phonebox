// Shared bits of the Claude-side folder picker, used by both typed-chat.js (its own richer picker, with
// recent/pinned tabs and hardware-back handling) and task-buttons.js (a simpler one-shot picker for the
// folder field of a task button). The server (GET /chat/workspaces) is the only source of truth for which
// folders exist and what they're called — there's no fixed list on the phone — so this just remembers the
// friendly names of the configured roots the last time they were fetched, for the cases (like the top bar's
// label, before anything has been browsed yet) where a name is needed without a fresh fetch.
import { h, haptic, tp, api, store } from '../main.js';

const ROOT_LABELS_CACHE_KEY = 'phoneboxWorkspaceRootLabels';

function cachedRootLabels() {
  return store.get(ROOT_LABELS_CACHE_KEY, {});
}

function rememberRootLabels(items) {
  const map = cachedRootLabels();
  for (const item of items) {
    if (item?.path && item?.name) map[item.path] = item.name;
  }
  store.set(ROOT_LABELS_CACHE_KEY, map);
}

/** A friendly name for path: a remembered root name if there is one, otherwise just the last path segment. */
export function workspaceLabel(path) {
  if (!path) return tp('Working folder');
  const known = cachedRootLabels()[path];
  if (known) return known;
  const base = path.replace(/\/+$/, '').split('/').pop();
  return base || path;
}

/** Breadcrumbs from a remembered root down to path, or a single crumb with path itself if it isn't under
 * any root this phone has seen yet (e.g. right after the app starts, before anything has been browsed). */
export function crumbsFor(path) {
  if (!path) return [];
  const labels = cachedRootLabels();
  const root = Object.keys(labels).find((r) => path === r || path.startsWith(r + '/'));
  if (!root) return [{ label: path, path }];
  const crumbs = [{ label: labels[root], path: root }];
  const rest = path.slice(root.length).replace(/^\/+/, '');
  if (!rest) return crumbs;
  let acc = root;
  for (const part of rest.split('/')) {
    acc += '/' + part;
    crumbs.push({ label: part, path: acc });
  }
  return crumbs;
}

/** GET /chat/workspaces for path ('' = the configured roots). Remembers root names as they come back,
 * so workspaceLabel/crumbsFor keep working later without a fresh fetch. */
export async function fetchWorkspaceChildren(path) {
  const r = await api('/chat/workspaces' + (path ? '?path=' + encodeURIComponent(path) : ''), 'GET', 8000);
  const items = Array.isArray(r?.items) ? r.items : [];
  if (!path) rememberRootLabels(items);
  return items;
}

/** A standalone folder-picker modal (crumbs + search + list), for a one-shot choice outside of typed-chat's
 * own richer picker. Closes itself on backdrop click or Cancel; onChoose(path) is called once, right before
 * closing, when a folder is actually picked. */
export function openFolderPicker({ current, onChoose }) {
  const wrap = h('div', 'tbw-modal');
  const crumbs = h('div', 'tcw-picker-crumbs');
  const search = document.createElement('input');
  search.className = 'tcw-picker-search';
  search.type = 'text';
  search.placeholder = tp('Find a folder…');
  const list = h('div', 'tcw-picker-list');
  const hereBtn = h('button', 'tcw-picker-here', tp('Choose this folder'));
  hereBtn.type = 'button';
  const cancelBtn = h('button', 'tbw-btn2', tp('Cancel'));
  cancelBtn.type = 'button';
  cancelBtn.onclick = () => wrap.remove();
  const card = h('div', 'tbw-card tcw-picker-card', crumbs, search, list, hereBtn, cancelBtn);
  wrap.append(card);
  wrap.onclick = (e) => { if (e.target === wrap) wrap.remove(); };

  let browsePath = '';
  let children = [];
  let loadToken = 0;

  function choose(path) {
    onChoose(path);
    wrap.remove();
  }

  function render() {
    crumbs.replaceChildren(...crumbsFor(browsePath).map((c, i, arr) => {
      const b = h('button', 'tcw-crumb' + (i === arr.length - 1 ? ' on' : ''), c.label);
      b.type = 'button';
      b.addEventListener('click', () => { haptic(); load(c.path); });
      return b;
    }));
    hereBtn.hidden = !browsePath;
    hereBtn.onclick = () => { haptic(); choose(browsePath); };
    const filter = search.value.trim().toLowerCase();
    const filtered = children.filter((c) => !filter || c.name.toLowerCase().includes(filter));
    if (!filtered.length) {
      list.replaceChildren(h('div', 'tcw-picker-empty',
        !browsePath && !children.length
          ? tp('No folders are set up yet. Add one to the agent\u2019s workspaces setting.')
          : tp('No folders here.')));
      return;
    }
    list.replaceChildren(...filtered.map((c) => {
      const row = h('button', 'tcw-picker-row', h('span', 'tcw-picker-row-name', c.name));
      row.type = 'button';
      row.addEventListener('click', () => { haptic(); load(c.path); });
      return row;
    }));
  }

  async function load(path) {
    const token = ++loadToken;
    list.replaceChildren(h('div', 'tcw-picker-empty', tp('Loading…')));
    let items;
    try {
      items = await fetchWorkspaceChildren(path);
    } catch (_) {
      if (token === loadToken) list.replaceChildren(h('div', 'tcw-picker-empty', tp('Could not reach the computer.')));
      return;
    }
    if (token !== loadToken) return;
    browsePath = path;
    children = items;
    render();
  }

  search.addEventListener('input', render);
  document.body.append(wrap);
  const startCrumbs = crumbsFor(current || '');
  load(startCrumbs.length > 1 ? startCrumbs[startCrumbs.length - 2].path : '');
  return wrap;
}
