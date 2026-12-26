// A real six-page layout (6 full-page widgets, portrait, both bars shown, page dots at the bottom) must never
// let the global chrome (#apHistBtn moved into #dots, the #pcBanner offline/wake pill, the #dots row itself) sit
// on top of a page's own content, nor vice versa (2026-12-27). Viewport: S24 portrait CSS px (360 x 780) minus
// the 3-button nav bar and status bar the app already carves out of the WebView itself (about 48 + 24 dp -> 72 px
// at 1x CSS px), so 360 x 708 here.
const { test, expect } = require('@playwright/test');
const { scanOverlaps } = require('./overlap-scan');

const VIEWPORT = { width: 360, height: 708 };

const SIX_PAGES = [
  { id: 'voice', title: 'Voice chat', widgets: [{ id: 'w1', type: 'voice-chat', x: 0, y: 0, w: 12, h: 6, options: {} }] },
  { id: 'files', title: 'Phone files', widgets: [{ id: 'w1', type: 'phone-files', x: 0, y: 0, w: 12, h: 6, options: {} }] },
  { id: 'system', title: 'System', widgets: [
    { id: 'w1', type: 'chart', x: 0, y: 0, w: 6, h: 3, options: { metrics: ['cpu'] } },
    { id: 'w2', type: 'chart', x: 6, y: 0, w: 6, h: 3, options: { metrics: ['gpu'] } },
    { id: 'w3', type: 'meters', x: 0, y: 3, w: 6, h: 3, options: {} },
    { id: 'w4', type: 'chart', x: 6, y: 3, w: 6, h: 3, options: { metrics: ['ram'] } },
  ] },
  { id: 'task-pages', title: 'Frequent tasks', widgets: [{ id: 'w1', type: 'task-buttons', x: 0, y: 0, w: 12, h: 6, options: {} }] },
  { id: 'activity-pages', title: 'Workers & jobs', widgets: [{ id: 'w1', type: 'activity-list', x: 0, y: 0, w: 12, h: 6, options: {} }] },
  { id: 'chat-pages', title: 'Chat', widgets: [{ id: 'w1', type: 'typed-chat', x: 0, y: 0, w: 12, h: 6, options: {} }] },
];

// task-buttons, activity-list and the chat's history backfill are not in tools/pages/demo.js (custom widgets of
// this fork, 2026-12-26): fed a few realistic rows here so the pages render full, not an empty/error state, which
// is the layout this suite is meant to catch overlap in (a lineup of full-page widgets with real content, not
// blank placeholders).
//
// page.route() cannot see these requests at all (2026-12-27, found when every capture of these two pages showed
// "Could not reach the computer." instead of real rows): demo.js itself replaces window.fetch wholesale and answers
// every /api/* path from its own in-page handle() switch, without ever letting the request reach the network layer
// route() intercepts. A route-based fake can only ever catch the few paths demo.js's own fetch falls through to
// realFetch for (/api/font, /api/pets) - task/activity/voicechat are not among them, so the real fetch, and so
// route(), was never reached; main.js's own retry (every 4-5s) kept calling the same dead end.
//
// Instead this wraps window.fetch a second time, through an accessor property so it works regardless of whether
// demo.js's own script (which does `window.fetch = ...`) runs before or after this init script: the getter always
// returns this wrapper, and the setter remembers whatever is assigned (demo.js's own fetch) as the fallback for
// every path not faked here.
async function fakeAgentApis(page) {
  await page.addInitScript(() => {
    let inner = window.fetch.bind(window);
    const json = (body) => new Response(JSON.stringify(body), { status: 200, headers: { 'content-type': 'application/json' } });
    const FAKES = {
      '/agent/api/tasks': () => json({ items: [
        { id: 't1', name: 'Build' }, { id: 't2', name: 'Deploy' }, { id: 't3', name: 'Check logs' },
      ] }),
      '/agent/api/activity': () => json({
        workers: [{ name: 'w1', role: 'fix', dir: 'sample-project', elapsedSec: 120 }, { name: 'w2', role: 'review', dir: 'other-project', elapsedSec: 45 }],
        jobs: [{ name: 'nightly-build', elapsedSec: 300 }],
      }),
      '/agent/api/voicechat/say/recent': () => json({ items: [] }),
    };
    const wrapper = async (input, init) => {
      const url = new URL(typeof input === 'string' ? input : input.url, location.href);
      const fake = FAKES[url.pathname];
      if (fake) return fake();
      return inner(input, init);
    };
    Object.defineProperty(window, 'fetch', { configurable: true, get: () => wrapper, set: (v) => { inner = v; } });
  });
}

async function openSixPageLayout(page, { language = 'en', overrides = {} } = {}) {
  await fakeAgentApis(page);
  await page.setViewportSize(VIEWPORT);
  await page.goto('/panel/style.css');
  await page.evaluate(({ pages, language, overrides }) => {
    localStorage.clear();
    localStorage.setItem('typedChatEngine', '"claude"');
    localStorage.setItem('pb-demo-config', JSON.stringify({
      night: { enabled: false }, rules: [], shortcuts: [], pages,
      display: { idleReturnSec: 0, minDwellSec: 0, switchCountdownSec: 0, language, orientation: 'portrait', pageBar: 'dots', ...overrides },
    }));
  }, { pages: SIX_PAGES, language, overrides });
  await page.goto('/panel/');
  await expect(page.locator('#dots .dot')).toHaveCount(SIX_PAGES.length);
}

const goPage = (page, i) => page.evaluate(async (i) => (await import('/panel/main.js')).goPage(i, true), i);

for (let i = 0; i < SIX_PAGES.length; i++) {
  const p = SIX_PAGES[i];
  test(`page "${p.id}" (${p.widgets.map((w) => w.type).join('+')}): no overlap, nothing off-screen`, async ({ page }) => {
    await openSixPageLayout(page);
    await goPage(page, i);
    await page.waitForTimeout(150); // widgets' own async render (native/API-fed content) settling
    const { offscreen, overlaps } = await scanOverlaps(page);
    expect(overlaps, JSON.stringify(overlaps)).toEqual([]);
    expect(offscreen, JSON.stringify(offscreen)).toEqual([]);
  });
}

test('page "voice" offline, with the Wake button shown: #apHistBtn/#pcBanner still clear of the widget', async ({ page }) => {
  // main.js reads window.Android into its own `bridge` once, at load, so this has to be in place before the first
  // navigation (like wake-button.spec.js's own open()) - setting it afterwards leaves wakeRender() calling a bridge
  // that still has no canWake(), and #wake never shows.
  await page.addInitScript(() => {
    window.Android = { pcs: () => JSON.stringify([{ id: 'pc1', name: 'Desk', active: true }]), canWake: () => true, wakePc: () => true };
    window.__phoneboxKey = 'k';
  });
  await openSixPageLayout(page);
  await goPage(page, 0);
  await page.evaluate(async () => (await import('/panel/main.js')).setOnline(false));
  await expect(page.locator('#offline')).toBeVisible();
  await expect(page.locator('#wake')).toBeVisible({ timeout: 2000 }); // wakeRender() polls canWake() every real second, no fake clock here
  const { offscreen, overlaps } = await scanOverlaps(page);
  expect(overlaps, JSON.stringify(overlaps)).toEqual([]);
  expect(offscreen, JSON.stringify(offscreen)).toEqual([]);
});

test('page "chat-pages" with the on-screen keyboard shrinking the viewport: chat input still clear of #dots', async ({ page }) => {
  await openSixPageLayout(page);
  await goPage(page, 5);
  // a real on-screen keyboard shrinks the visual viewport height; simulated the way other chat tests in this suite do
  await page.setViewportSize({ width: VIEWPORT.width, height: Math.round(VIEWPORT.height * 0.55) });
  await page.waitForTimeout(150);
  const { offscreen, overlaps } = await scanOverlaps(page);
  expect(overlaps, JSON.stringify(overlaps)).toEqual([]);
  expect(offscreen, JSON.stringify(offscreen)).toEqual([]);
});

test('a narrow 360px phone keeps the dots row usable with History and all 6 dots', async ({ page }) => {
  await openSixPageLayout(page);
  const bar = await page.locator('#dots').boundingBox();
  expect(bar.x).toBeGreaterThanOrEqual(0);
  expect(bar.x + bar.width).toBeLessThanOrEqual(VIEWPORT.width);
  await expect(page.locator('#apHistBtn')).toBeVisible();
  const hist = await page.locator('#apHistBtn').boundingBox();
  expect(hist.x).toBeGreaterThanOrEqual(0);
  expect(hist.x + hist.width).toBeLessThanOrEqual(VIEWPORT.width);
});

test('Korean, landscape: still no overlap on the system page (2x2 chart/meters grid)', async ({ page }) => {
  await openSixPageLayout(page, { language: 'ko' });
  await page.setViewportSize({ width: 780, height: 360 });
  await goPage(page, 2);
  await page.waitForTimeout(150);
  const { offscreen, overlaps } = await scanOverlaps(page);
  expect(overlaps, JSON.stringify(overlaps)).toEqual([]);
  expect(offscreen, JSON.stringify(offscreen)).toEqual([]);
});

test('the page-bar docked at the bottom (Settings > Display > Page navigation: Always) still clears #apHistBtn from page content', async ({ page }) => {
  await openSixPageLayout(page, { overrides: { pageBar: 'bar' } });
  await goPage(page, 0);
  await page.waitForTimeout(150);
  await expect(page.locator('#dots')).toHaveClass(/pagebar/);
  await expect(page.locator('#apHistBtn')).toBeVisible();
  const { offscreen, overlaps } = await scanOverlaps(page);
  expect(overlaps, JSON.stringify(overlaps)).toEqual([]);
  expect(offscreen, JSON.stringify(offscreen)).toEqual([]);
});

test('the page bar turned off (Settings > Display > Page navigation: Hidden) still leaves #apHistBtn reachable and clear', async ({ page }) => {
  await openSixPageLayout(page, { overrides: { pageBar: 'hidden' } });
  await goPage(page, 0);
  await page.waitForTimeout(150);
  await expect(page.locator('#apHistBtn')).toBeVisible();
  const { offscreen, overlaps } = await scanOverlaps(page);
  expect(overlaps, JSON.stringify(overlaps)).toEqual([]);
  expect(offscreen, JSON.stringify(offscreen)).toEqual([]);
});

// This is the proof the scanner itself is not a rubber stamp. Reproduces 0.13.29's exact geometry for the three
// elements this round's fix changed (fixtures/baseline-9cfcea59-geometry.css, copied byte-for-byte from the
// `#apHistBtn`/`#offline`/`#wake` rules and the (unshrunk) `#pager`/`.page` height rule at commit 9cfcea59, before
// both this round's #apHistBtn/#offline/#wake fix and the earlier bar-vs-element fix) as an override stylesheet on
// top of the current, otherwise-unmodified build and its real widgets/demo data — not a whole separate old engine
// run against a config schema it predates, which main.js's own page-filtering made unreliable to compare (an old
// main.js on a two-page config kept only 1 of 2 pages; tracking that down was out of this round's scope).
// The old fixed #apHistBtn (top:198px) and the old fixed #offline (top:28px) must show up sitting on top of the
// voice-chat widget, which fills the whole page, the way a full-page widget actually does on a real device.
test('@baseline the scanner catches the old floating #apHistBtn/#offline over a full-page widget (9cfcea59 geometry)', async ({ page }) => {
  const fs = require('fs');
  const path = require('path');
  await openSixPageLayout(page);
  await goPage(page, 0);
  await page.addStyleTag({ content: fs.readFileSync(path.join(__dirname, 'fixtures', 'baseline-9cfcea59-geometry.css'), 'utf8') });
  await page.evaluate(() => document.body.classList.add('offline'));
  await page.waitForTimeout(150);
  const { offscreen, overlaps } = await scanOverlaps(page);
  expect(overlaps.length + offscreen.length).toBeGreaterThan(0);
});
