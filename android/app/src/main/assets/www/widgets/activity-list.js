import { h, idle, tp, api, fmtDur } from '../main.js';
import { W } from '../registry.js';

const POLL_MS = 5000;

// GET /api/activity forwards the relay's own body (app/activity.py's get_activity()) as-is on success: workers
// each carry elapsedSec already computed server-side, so no clock math against a start time is needed here.
const elapsedText = (elapsedSec) => (Number.isFinite(elapsedSec) ? fmtDur(Math.max(0, elapsedSec) * 1000) : '—');

// The agent itself answers these two HTTP statuses when it cannot reach the relay at all (Program.cs's
// GET /api/activity): the relay's own {ok:false,error} (e.g. "hostproc not found") comes back as a normal 200 and is
// shown as-is instead, in load() below.
const AGENT_ERROR_TEXT = {
  403: () => tp('The computer has not turned this mode on yet.'),
  502: () => tp("Could not understand the relay's reply."),
};

W['activity-list'] = {
  needs: ['tick'],
  create(box, { o }) {
    const head = h('div', 'w-head', h('span', 's-label', o.title || tp('Activity')));
    const workersCol = h('div', 'acl-col');
    const jobsCol = h('div', 'acl-col');
    const body = h('div', 'acl-body', workersCol, jobsCol);
    const errRow = h('div', 'acl-err');
    errRow.hidden = true;
    box.append(head, body, errRow);

    let lastPoll = 0;
    let loading = false;

    function renderWorkers(workers) {
      workersCol.replaceChildren(
        h('div', 'acl-col-title', tp('Workers')),
        ...(workers.length ? workers.map((wk) => h('div', 'acl-row',
          h('span', 'acl-name', wk.name || ''),
          h('span', 'acl-sub', wk.role || ''),
          h('span', 'acl-sub', wk.dir || ''),
          h('span', 'acl-time', elapsedText(wk.elapsedSec)),
        )) : [h('div', 'acl-empty', tp('None running.'))]),
      );
    }

    function renderJobs(jobs) {
      jobsCol.replaceChildren(
        h('div', 'acl-col-title', tp('Automations')),
        ...(jobs.length ? jobs.map((j) => h('div', 'acl-row',
          h('span', 'acl-name', j.name || ''),
          h('span', 'acl-time', elapsedText(j.elapsedSec)),
        )) : [h('div', 'acl-empty', tp('None running.'))]),
      );
    }

    async function load() {
      if (loading) return;
      loading = true;
      try {
        const r = await api('/activity', 'GET', 5000);
        if (r?.ok === false) {
          errRow.textContent = String(r.error || tp('Could not load activity.'));
          errRow.hidden = false;
          workersCol.replaceChildren();
          jobsCol.replaceChildren();
          return;
        }
        errRow.hidden = true;
        renderWorkers(Array.isArray(r?.workers) ? r.workers : []);
        renderJobs(Array.isArray(r?.jobs) ? r.jobs : []);
      } catch (error) {
        const text = AGENT_ERROR_TEXT[error?.status];
        errRow.textContent = text ? text() : tp('Could not reach the computer.');
        errRow.hidden = false;
      } finally {
        loading = false;
      }
    }

    load();
    lastPoll = Date.now();
    return {
      update() {
        if (idle() || Date.now() - lastPoll < POLL_MS) return;
        lastPoll = Date.now();
        load();
      },
    };
  },
};
