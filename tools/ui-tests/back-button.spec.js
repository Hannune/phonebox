// Back (hardware or gesture) closes whatever is open on top, one layer at a time, like any other Android app
// (2026-12-25), and only once nothing is left does window.onAndroidBack() answer false so MainActivity backgrounds
// the app instead of calling it again.
const { test, expect } = require('@playwright/test');

const back = (page) => page.evaluate(() => window.onAndroidBack());

test('Back folds the approval card away instead of answering it, and the approval history reopens it', async ({ page }) => {
  await page.goto('/panel/');
  await expect(page.locator('.w').first()).toBeVisible();
  const prompt = page.locator('#approval');

  await page.evaluate(() => window.PhoneBoxDemo.ask({ source: 'Claude Code', tool: 'Run a command', detail: 'ls' }));
  await expect(prompt).toBeVisible();

  expect(await back(page)).toBe(true);
  await expect(prompt).toBeHidden();
  const pending = await page.evaluate(() => fetch('/api/approvals').then((r) => r.json()));
  expect(pending.items.length).toBe(1); // still open — Back must not have allowed or denied it

  await page.locator('#apHistBtn').click();
  await expect(page.locator('#apHist')).toBeVisible();
  await page.locator('.ah-item.pending').click();
  await expect(page.locator('#apHist')).toBeHidden();
  await expect(prompt).toBeVisible(); // reopened from its pending row
});

test("Back closes the approval history's detail view, then the list, before reaching the approval card underneath", async ({ page }) => {
  await page.goto('/panel/');
  await expect(page.locator('.w').first()).toBeVisible();

  await page.evaluate(() => window.PhoneBoxDemo.ask({ source: 'Claude Code', tool: 'Run a command', detail: 'ls' }));
  await page.locator('#apHistBtn').click();
  await expect(page.locator('#apHist')).toBeVisible();
  // the demo has no /approvals/history data; open the detail panel directly, as aod.spec.js does for #approval.
  await page.evaluate(() => { document.getElementById('apHistDetail').hidden = false; });

  expect(await back(page)).toBe(true);
  await expect(page.locator('#apHistDetail')).toBeHidden();
  await expect(page.locator('#apHist')).toBeVisible(); // the list is still open, one layer at a time

  expect(await back(page)).toBe(true);
  await expect(page.locator('#apHist')).toBeHidden();
  await expect(page.locator('#approval')).toBeVisible(); // the card underneath, untouched
});

test('Back steps the page bar back through the pages it actually visited, then leaves the app', async ({ page }) => {
  const pages = ['one', 'two', 'three'].map((id) => ({ id, title: id, widgets: [
    { id: 'n-' + id, type: 'note', x: 0, y: 0, w: 12, h: 6, options: { text: id } },
  ] }));
  await page.goto('/panel/style.css');
  await page.evaluate((pages) => {
    localStorage.clear();
    localStorage.setItem('pb-demo-config', JSON.stringify({
      night: { enabled: false }, rules: [], shortcuts: [], pages, display: { idleReturnSec: 0 },
    }));
  }, pages);
  await page.goto('/panel/');
  const activeDot = () => page.locator('#dots i').evaluateAll((d) => d.findIndex((x) => x.classList.contains('on')));
  await expect(page.locator('#dots i')).toHaveCount(3);
  // the page loads showing night briefly until setNight(false) applies; an arrow key pressed during that instant
  // only wakes it (main.js onAndroidKey's wasNight guard) instead of moving a page.
  await expect(page.locator('body')).not.toHaveClass(/night/);
  expect(await activeDot()).toBe(0);

  await page.keyboard.press('ArrowRight'); // one -> two
  await expect.poll(activeDot).toBe(1);
  await page.keyboard.press('ArrowRight'); // two -> three
  await expect.poll(activeDot).toBe(2);

  expect(await back(page)).toBe(true);
  await expect.poll(activeDot).toBe(1); // back to two, not straight to the home page
  expect(await back(page)).toBe(true);
  await expect.poll(activeDot).toBe(0); // back to one, the page this run started on

  expect(await back(page)).toBe(false); // nothing left: MainActivity backgrounds the app instead
});

test('Back on the chat folder picker goes up one crumb, then closes it, before the page history', async ({ page }) => {
  const pages = [{ id: 'chat', title: 'Chat', widgets: [
    { id: 'tc', type: 'typed-chat', x: 0, y: 0, w: 12, h: 12, options: {} },
  ] }];
  await page.goto('/panel/style.css');
  await page.evaluate((pages) => {
    localStorage.clear();
    localStorage.setItem('typedChatEngine', '"claude"');
    localStorage.setItem('pb-demo-config', JSON.stringify({
      night: { enabled: false }, rules: [], shortcuts: [], pages, display: { idleReturnSec: 0 },
    }));
  }, pages);
  await page.goto('/panel/');
  // demo.js answers every /api/... path itself (window.fetch), never touching the network, so page.route() cannot
  // see it; /chat/workspaces is not one demo.js implements, so this layers a fake answer in front of its fetch.
  await page.evaluate(() => {
    const real = window.fetch;
    window.fetch = async (input, init) => {
      const url = new URL(typeof input === 'string' ? input : input.url, location.href);
      if (!url.pathname.endsWith('/chat/workspaces')) return real(input, init);
      const path = url.searchParams.get('path');
      const items = !path ? [{ name: 'work', path: '/home/me/work' }] : [{ name: 'inner', path: path + '/inner' }];
      return new Response(JSON.stringify({ items }), { status: 200, headers: { 'Content-Type': 'application/json' } });
    };
  });
  await expect(page.locator('.tcw-wspath')).toBeVisible();

  await page.locator('.tcw-wspath').click();
  await expect(page.locator('.tcw-picker')).toBeVisible();
  await expect(page.locator('.tcw-picker-row-name')).toHaveText('work');
  await page.locator('.tcw-picker-row').click(); // browse into /home/me/work
  await expect(page.locator('.tcw-crumb.on')).toHaveText('work'); // the server's own "name" for this root
  await expect(page.locator('.tcw-picker-row-name')).toHaveText('inner');

  expect(await back(page)).toBe(true);
  await expect(page.locator('.tcw-picker')).toBeVisible(); // still open, one level up
  await expect(page.locator('.tcw-picker-row-name')).toHaveText('work');

  expect(await back(page)).toBe(true);
  await expect(page.locator('.tcw-picker')).toBeHidden(); // the root level: this Back closes it
});

const emit = (page, kind, data) => page.evaluate(([k, d]) => window.PhoneBoxDemo.emit(k, d), [kind, data]);
const threePages = ['one', 'two', 'three'].map((id) => ({ id, title: id, widgets: [
  { id: 'n-' + id, type: 'note', x: 0, y: 0, w: 12, h: 6, options: { text: id } },
] }));
async function showThreePages(page, display = {}) {
  await page.goto('/panel/style.css');
  await page.evaluate(({ pages, display }) => {
    localStorage.clear();
    localStorage.setItem('pb-demo-config', JSON.stringify({
      night: { enabled: false }, rules: [], shortcuts: [], pages, display: { idleReturnSec: 0, ...display },
    }));
  }, { pages: threePages, display });
  await page.goto('/panel/');
  await expect(page.locator('#dots i')).toHaveCount(3);
  // the page loads showing night briefly until setNight(false) applies; an arrow key pressed during that instant
  // only wakes it (main.js onAndroidKey's wasNight guard) instead of moving a page.
  await expect(page.locator('body')).not.toHaveClass(/night/);
}
const activeDot = (page) => page.locator('#dots i').evaluateAll((d) => d.findIndex((x) => x.classList.contains('on')));

test('an automatic page switch (a rule or webhook) does not give Back something to undo', async ({ page }) => {
  // Real time, not a mocked clock: the page switch this test checks is a real (CSS-driven) smooth scroll, which runs
  // on the browser's own clock regardless of a faked JS Date — goingTo's 1500 ms window must be read against the
  // same clock the animation itself keeps, or it reads as already-expired before the real scroll event arrives.
  await showThreePages(page, { minDwellSec: 0, touchGraceSec: 0, switchCountdownSec: 0 });
  await expect(page.locator('#dots i')).toHaveCount(3);
  expect(await activeDot(page)).toBe(0);

  await page.keyboard.press('ArrowRight'); // one -> two: a real move on the panel, pushes "one"
  await expect.poll(() => activeDot(page)).toBe(1);

  await emit(page, 'goto', { page: 'three', countdown: 0 }); // a rule/webhook jump: automatic, not a tap
  await expect.poll(() => activeDot(page)).toBe(2);

  expect(await back(page)).toBe(true);
  await expect.poll(() => activeDot(page)).toBe(0); // straight back to "one" — the automatic two->three hop left no entry
  expect(await back(page)).toBe(false); // only the one real move was ever recorded
});

test('Back skips a history entry for a page removed since, instead of getting stuck', async ({ page }) => {
  await showThreePages(page);
  await expect(page.locator('#dots i')).toHaveCount(3);

  await page.keyboard.press('ArrowRight'); // one -> two, pushes "one"
  await expect.poll(() => activeDot(page)).toBe(1); // wait for this move to land before the next key (real scroll time)
  await page.keyboard.press('ArrowRight'); // two -> three, pushes "two"
  await expect.poll(() => activeDot(page)).toBe(2);

  // "two" is removed from the layout entirely while the panel keeps running (a config push) — buildLayout() keeps
  // showing "three" (found again by id), but the history entry for the now-gone "two" must not get Back stuck.
  await page.evaluate((pages) => {
    const cfg = JSON.parse(localStorage.getItem('pb-demo-config'));
    cfg.pages = pages;
    localStorage.setItem('pb-demo-config', JSON.stringify(cfg));
  }, threePages.filter((p) => p.id !== 'two'));
  await emit(page, 'refresh');
  await expect(page.locator('#dots i')).toHaveCount(2);
  await expect.poll(() => activeDot(page)).toBe(1); // still "three", now at index 1

  expect(await back(page)).toBe(true);
  await expect.poll(() => activeDot(page)).toBe(0); // skipped the stale "two" entry straight to "one"
  expect(await back(page)).toBe(false); // nothing stuck: history is genuinely empty now

  // navigatingBack must not have been left stuck true by the skip: a fresh move right after is still recorded
  await page.keyboard.press('ArrowRight'); // one -> three, pushes "one" again
  await expect.poll(() => activeDot(page)).toBe(1);
  expect(await back(page)).toBe(true);
  await expect.poll(() => activeDot(page)).toBe(0);
});

test('a chat folder picker left open on a page you swiped away from does not eat Back on another page', async ({ page }) => {
  const pages = [
    { id: 'chat', title: 'Chat', widgets: [{ id: 'tc', type: 'typed-chat', x: 0, y: 0, w: 12, h: 12, options: {} }] },
    { id: 'other', title: 'Other', widgets: [{ id: 'n-other', type: 'note', x: 0, y: 0, w: 12, h: 6, options: { text: 'other' } }] },
  ];
  await page.goto('/panel/style.css');
  await page.evaluate((pages) => {
    localStorage.clear();
    localStorage.setItem('typedChatEngine', '"claude"');
    localStorage.setItem('pb-demo-config', JSON.stringify({
      night: { enabled: false }, rules: [], shortcuts: [], pages, display: { idleReturnSec: 0 },
    }));
  }, pages);
  await page.goto('/panel/');
  await expect(page.locator('.tcw-wspath')).toBeVisible();

  await page.locator('.tcw-wspath').click();
  await expect(page.locator('.tcw-picker')).toBeVisible(); // opened on page "chat"

  await page.keyboard.press('ArrowRight'); // chat -> other, picker left open behind, out of sight
  expect(await activeDot(page)).toBe(1);

  expect(await back(page)).toBe(true);
  expect(await activeDot(page)).toBe(0); // page history, not the invisible picker on the page just left
  await expect(page.locator('.tcw-picker')).toBeVisible(); // back on "chat": the picker was never actually closed

  expect(await back(page)).toBe(true);
  await expect(page.locator('.tcw-picker')).toBeHidden(); // now it IS visible on screen, so this Back reaches it
});
