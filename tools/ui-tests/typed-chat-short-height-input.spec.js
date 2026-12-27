// At a short box height (landscape, or a keyboard covering most of the page), the typed-chat widget's header,
// engine buttons, folder row and message list together can be taller than the box. Before the tcw-scroll wrapper
// (2026-12-27), the input/send bar was a plain flex-column sibling after all of that, so it was pushed below the
// visible box and clipped by .widget's overflow:hidden instead of the header/engines scrolling out of the way.
const { test, expect } = require('@playwright/test');

test('the message input and send button stay visible when the chat box is too short for everything above them', async ({ page }) => {
  const pages = [{ id: 'chat', title: 'Chat', widgets: [
    { id: 'tc', type: 'typed-chat', x: 0, y: 0, w: 12, h: 12, options: {} },
  ] }];
  await page.goto('/panel/style.css');
  await page.evaluate((pages) => {
    localStorage.clear();
    localStorage.setItem('typedChatEngine', '"claude"');
    const workspace = '/home/user/project';
    localStorage.setItem('typedChatWorkspace', JSON.stringify(workspace));
    // a long-ish conversation plus the Claude-only workspace row, on top of the short viewport set below.
    const messages = Array.from({ length: 8 }, (_, i) => ({
      role: i % 2 === 0 ? 'user' : 'assistant',
      text: 'message number ' + i + ' with enough text to take its own line in the bubble',
    }));
    localStorage.setItem('typedChatMessages:claude:' + workspace, JSON.stringify(messages));
    localStorage.setItem('pb-demo-config', JSON.stringify({
      night: { enabled: false }, rules: [], shortcuts: [], pages, display: { idleReturnSec: 0 },
    }));
  }, pages);
  // simulates landscape with most of the screen eaten by the on-screen keyboard: shorter than the
  // header + engine buttons + folder row can fit above the input bar at their own min-height.
  await page.setViewportSize({ width: 1280, height: 220 });
  await page.goto('/panel/');

  // .w-typed-chat itself is the clipping box (overflow: hidden) — a widget pushed below its bottom edge is
  // still "visible" by viewport/DOM standards (Playwright's toBeVisible() does not check this), just invisible
  // to the user, which is exactly what the pre-fix bug looked like.
  const card = page.locator('.w-typed-chat');
  const input = page.locator('.tcw-input');
  const send = page.locator('.tcw-send');
  await expect(input).toBeVisible();
  await expect(send).toBeVisible();

  const [cardBox, inputBox, sendBox] = await Promise.all([card.boundingBox(), input.boundingBox(), send.boundingBox()]);
  for (const box of [inputBox, sendBox]) {
    expect(box.y).toBeGreaterThanOrEqual(cardBox.y);
    expect(box.y + box.height).toBeLessThanOrEqual(cardBox.y + cardBox.height);
  }
});
