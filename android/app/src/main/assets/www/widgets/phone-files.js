import { h, haptic, tp } from '../main.js';
import { W } from '../registry.js';
import { every } from './helpers.js';

const native = (method, ...args) => {
  if (typeof Android === 'undefined' || !window.__phoneboxKey || typeof Android[method] !== 'function') return null;
  try { return Android[method](window.__phoneboxKey, ...args); } catch (_) { return null; }
};

W['phone-files'] = {
  needs: ['tick'],
  create(box, { o }) {
    const toggle = h('input');
    toggle.type = 'checkbox';
    const outsideToggle = h('input');
    outsideToggle.type = 'checkbox';
    const list = h('div', 'pfl-list');
    const emptyNote = h('div', 'pfl-empty', tp('No folders selected. Tap Add folder to choose a folder.'));
    const add = h('button', 'pfl-add', tp('Add folder'));
    add.type = 'button';
    box.append(h('div', 'w-head', h('span', 's-label', o.title || tp('Phone files'))),
      h('label', 'pfl-toggle', toggle, h('span', null, tp('Allow the computer to request files'))),
      h('label', 'pfl-toggle', outsideToggle, h('span', null, tp('Also allow files outside the selected folders, with my permission each time'))),
      emptyNote, list, add);
    let last = '';
    const refresh = () => {
      const state = native('fileAccessState');
      if (!state || state === last) return;
      last = state;
      let value;
      try { value = JSON.parse(state); } catch (_) { return; }
      toggle.checked = !!value.enabled;
      outsideToggle.checked = !!value.outsideEnabled;
      const folders = value.folders || [];
      emptyNote.hidden = folders.length > 0;
      list.replaceChildren(...folders.map((folder) => {
        const remove = h('button', 'pfl-remove', tp('Remove'));
        remove.type = 'button';
        remove.addEventListener('click', () => {
          haptic();
          native('fileAccessRemoveFolder', folder.uri);
          last = '';
          refresh();
        });
        return h('div', 'pfl-folder', h('span', null, folder.label || folder.root || folder.uri), remove);
      }));
    };
    toggle.addEventListener('change', () => {
      haptic();
      native('fileAccessSetEnabled', toggle.checked);
      last = '';
      refresh();
    });
    outsideToggle.addEventListener('change', () => {
      haptic();
      native('fileAccessSetOutsideEnabled', outsideToggle.checked);
      last = '';
      refresh();
    });
    add.addEventListener('click', () => {
      haptic();
      native('fileAccessAddFolder');
    });
    refresh();
    const tick = every(2000, refresh);
    return { update: tick };
  },
};
