// The chat page's own in-flow History button (tcw-hist) sat under the fixed #offline pill ("Not connected
// to the computer") at the same top-right corner while the PC was unreachable (2026-12-25, measured with
// getBoundingClientRect: both occupied x694-753/y28-49).
const { test, expect } = require('@playwright/test');

test('tcw-hist (chat page History button) does not sit under the offline pill', async ({ page }) => {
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
  await expect(page.locator('.tcw-hist')).toBeVisible();
  await page.evaluate(() => document.body.classList.add('offline'));
  await expect(page.locator('#offline')).toBeVisible();

  const [hist, offline] = await Promise.all([
    page.locator('.tcw-hist').boundingBox(),
    page.locator('#offline').boundingBox(),
  ]);
  const overlaps = hist.y < offline.y + offline.height && hist.y + hist.height > offline.y
    && hist.x < offline.x + offline.width && hist.x + hist.width > offline.x;
  expect(overlaps).toBe(false);
});
