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
    const list = h('div', 'pf-list');
    const add = h('button', 'btn', tp('Add folder'));
    add.type = 'button';
    box.append(h('div', 'w-head', h('span', 's-label', o.title || tp('Phone files'))),
      h('label', 'pf-toggle', toggle, tp('Allow the computer to request files')),
      h('label', 'pf-toggle', outsideToggle, tp('Also allow files outside the selected folders, with my permission each time')),
      list, add);
    let last = '';
    const refresh = () => {
      const state = native('fileAccessState');
      if (!state || state === last) return;
      last = state;
      let value;
      try { value = JSON.parse(state); } catch (_) { return; }
      toggle.checked = !!value.enabled;
      outsideToggle.checked = !!value.outsideEnabled;
      list.replaceChildren(...(value.folders || []).map((folder) => {
        const remove = h('button', 'btn', tp('Remove'));
        remove.type = 'button';
        remove.addEventListener('click', () => {
          haptic();
          native('fileAccessRemoveFolder', folder.uri);
          last = '';
          refresh();
        });
        return h('div', 'pf-folder', h('span', null, folder.label || folder.root || folder.uri), remove);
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
