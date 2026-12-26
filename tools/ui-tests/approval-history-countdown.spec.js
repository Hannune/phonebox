// The pending row in the approval history (Past approval requests) carries a live countdown (2026-12-25) so a request still
// waiting can be told apart from a finished one, and from each other, without opening the card.
const { test, expect } = require('@playwright/test');

test('the pending row in history shows a live countdown that ticks down each second', async ({ page }) => {
  await page.clock.install({ time: new Date('2026-12-01T12:00:00Z') });
  await page.goto('/panel/');
  await expect(page.locator('.w').first()).toBeVisible();

  await page.evaluate(() => window.PhoneBoxDemo.ask({ source: 'Claude Code', tool: 'Run a command', detail: 'ls' })); // demo fixes expiresAt at 90s
  await expect(page.locator('#approval')).toBeVisible();
  await page.evaluate(() => window.onAndroidBack()); // the card sits above #apHistBtn; Back folds it away first
  await page.locator('#apHistBtn').click();
  const pendingTime = page.locator('.ah-item.pending .ah-time');
  await expect(pendingTime).toHaveText(/1:2\d|1:3\d/); // ~90s left (a little under, for the setup steps just run)

  await page.clock.fastForward(60_000);
  await expect(pendingTime).toHaveText(/0:2\d/); // ~30s left, still counting without reopening the card

  await page.clock.fastForward(35_000); // past expiresAt: the request leaves the list rather than counting negative
  await expect(page.locator('.ah-item.pending')).toHaveCount(0);
});

test('a no-limit card shows "waiting for an answer" with the time it arrived, not a ten-year countdown', async ({ page }) => {
  // mirrors ClaudeHook.NoLimitMs (2026-12-25, "just leave it open"): ExpiresAt ten years out
  await page.clock.install({ time: new Date('2026-12-01T12:00:00Z') });
  await page.goto('/panel/');
  await expect(page.locator('.w').first()).toBeVisible();

  await page.evaluate(() => window.PhoneBoxDemo.ask({
    source: 'Claude Code', tool: 'Run a command', detail: 'ls',
    expiresAt: Date.now() + 10 * 365 * 24 * 3600 * 1000,
  }));
  await expect(page.locator('#approval')).toBeVisible();
  await expect(page.locator('#apTime')).toHaveText(/waiting for an answer/);

  await page.evaluate(() => window.onAndroidBack());
  await page.locator('#apHistBtn').click();
  await expect(page.locator('.ah-item.pending .ah-time')).toHaveText(/waiting for an answer/);

  // stays put well past where a real (clamped-to-an-hour) card would have expired
  await page.clock.fastForward(2 * 3600 * 1000);
  await expect(page.locator('.ah-item.pending')).toHaveCount(1);
});

test('two pending requests waiting at once can each be opened and answered from history, not just the first', async ({ page }) => {
  await page.goto('/panel/');
  await expect(page.locator('.w').first()).toBeVisible();
  const prompt = page.locator('#approval');

  await page.evaluate(() => window.PhoneBoxDemo.ask({ source: 'Claude Code', tool: 'Run a command', detail: 'first' }, false));
  await page.evaluate(() => window.PhoneBoxDemo.ask({ source: 'Claude Code', tool: 'Edit a file', detail: 'second' }, false));
  await expect(prompt).toBeVisible();
  await expect(prompt).toContainText('first'); // the floating card only ever shows the first of the queue

  await page.evaluate(() => window.onAndroidBack()); // the card sits above #apHistBtn; Back folds it away first
  await page.locator('#apHistBtn').click();
  await expect(page.locator('.ah-item.pending')).toHaveCount(2); // both show, not only approvals[0]

  // opening the second one from history must answer that one, not the first
  await page.locator('.ah-item.pending').nth(1).click();
  await expect(prompt).toBeVisible();
  await expect(prompt).toContainText('second');
  await prompt.getByRole('button', { name: 'Deny' }).click();
  await expect(prompt).toContainText('first'); // the queue moves on to what is left

  const pending = await page.evaluate(() => fetch('/api/approvals').then((r) => r.json()));
  expect(pending.items.map((a) => a.detail)).toEqual(['first']);
});
