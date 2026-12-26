// Shared overlap/off-screen scanner for six-page-layout-overlap.spec.js. Counts, against the real page as rendered
// (not guessed numbers): (a) pairs of visible, meaningful elements (interactive controls, a widget's own card box,
// or elements with their own direct text/icon) whose rectangles cross, excluding a parent and its own descendant,
// and (b) elements that spill past the viewport on an edge no scrollable ancestor already clips (a widget's own
// internal scroll list, e.g. activity-list's row list, is expected to run past its own box and is not a bug here).
//
// #overview, #night and .toast are the documented exceptions: something that appears briefly and then disappears,
// or that deliberately covers the whole screen, is allowed to sit on top of other content as long as it doesn't
// hide a button and stays inside the bar it belongs to. Their own internal layout is covered by the existing
// page-dots.spec.js (overview tiles) and wake-button.spec.js (the night Wake button), not here, so anything inside
// them, and anything they sit on top of, is left out of this generic scan. #ptitle (the page-name pill) is NOT one
// of these any more (2026-12-27): it used to be excluded here as if it were the same kind of transient overlay,
// which is exactly why this scanner missed it sitting on top of a widget's own title row in a six-page-layout
// screenshot - it is a real bug now fixed at the CSS/layout level (observePtitle in main.js), not a scanner
// exception, so it must stay in-scope to prove that fix and catch any regression of it.
const EXCLUDE_ROOTS = ['#overview', '#night', '.toast'];

/** @param {import('@playwright/test').Page} page */
async function scanOverlaps(page) {
  return page.evaluate((EXCLUDE_ROOTS) => {
    const isExcluded = (el) => EXCLUDE_ROOTS.some((sel) => {
      const root = document.querySelector(sel);
      return root && (root === el || root.contains(el));
    });
    // opacity is not inherited as a CSS value (a child's own computed opacity reads 1 even inside a 0-opacity
    // parent, e.g. #navCard when it is not .on), but it does multiply visually, so a bare own-opacity check missed
    // #navCard's own buttons entirely invisible underneath it (2026-12-27, found by this very test against #navCard,
    // not this round's own change — walks every ancestor up to body instead of just the element itself).
    const effectivelyHidden = (el) => {
      let node = el;
      while (node && node !== document.documentElement) {
        const cs = getComputedStyle(node);
        if (cs.display === 'none' || cs.visibility === 'hidden' || Number(cs.opacity || 1) === 0) return true;
        node = node.parentElement;
      }
      return false;
    };
    const all = Array.from(document.querySelectorAll('body *'));
    const visible = all.filter((el) => !isExcluded(el) && !el.closest('[hidden]') && !effectivelyHidden(el));
    const hasOwnText = (el) => Array.from(el.childNodes).some((n) => n.nodeType === 3 && n.textContent.trim());
    // SVG's own tagName keeps the case written in the markup ("svg", not "SVG" - unlike an HTML element, whose
    // tagName is always upper-cased), so comparing it against an upper-case set never matched and no <svg> icon was
    // ever counted (2026-12-27, found by this very test missing a graphics-card icon's real overlap).
    const INTERACTIVE = new Set(['BUTTON', 'A', 'INPUT', 'TEXTAREA', 'SELECT', 'SVG', 'IMG']);
    // a widget's own card box (.w.card, main.js's `h('div', 'w w-<type> card')`) has a real visible border/background
    // (style.css .card) but no text of its own (its content is all in children) - so without this it was never
    // counted as "meaningful", and the page-name pill sitting on top of a card's border was invisible to this scan
    // (2026-12-27, found from a six-page-layout screenshot of #ptitle over a widget's own title row).
    const meaningful = visible.filter((el) => INTERACTIVE.has(el.tagName.toUpperCase()) || el.getAttribute('role') === 'button' || hasOwnText(el) || el.classList.contains('card'));
    const rects = meaningful.map((el) => ({ el, r: el.getBoundingClientRect() })).filter(({ r }) => r.width > 0 && r.height > 0);

    // an element clipped by some ancestor's own scroll/overflow box is allowed to run past that box (it is reached
    // by scrolling, not actually invisible or off the real screen)
    const clippedByAncestor = (el) => {
      let node = el.parentElement;
      while (node && node !== document.body) {
        const cs = getComputedStyle(node);
        if (/(auto|scroll|hidden|clip)/.test(cs.overflow + cs.overflowX + cs.overflowY)) return true;
        node = node.parentElement;
      }
      return false;
    };

    const offscreen = [];
    for (const { el, r } of rects) {
      if (clippedByAncestor(el)) continue;
      if (r.left < -0.5 || r.top < -0.5 || r.right > innerWidth + 0.5 || r.bottom > innerHeight + 0.5) {
        offscreen.push({ id: el.id, cls: el.className?.toString?.() || '', tag: el.tagName, rect: { x: r.x, y: r.y, w: r.width, h: r.height } });
      }
    }

    const overlaps = [];
    for (let i = 0; i < rects.length; i++) {
      for (let j = i + 1; j < rects.length; j++) {
        const a = rects[i], b = rects[j];
        if (a.el.contains(b.el) || b.el.contains(a.el)) continue;
        const ar = a.r, br = b.r;
        const ox = Math.min(ar.right, br.right) - Math.max(ar.left, br.left);
        const oy = Math.min(ar.bottom, br.bottom) - Math.max(ar.top, br.top);
        if (ox > 1 && oy > 1) {
          overlaps.push({
            a: { id: a.el.id, cls: a.el.className?.toString?.() || '', tag: a.el.tagName },
            b: { id: b.el.id, cls: b.el.className?.toString?.() || '', tag: b.el.tagName },
            overlapPx: { w: Math.round(ox), h: Math.round(oy) },
          });
        }
      }
    }
    return { offscreen, overlaps };
  }, EXCLUDE_ROOTS);
}

module.exports = { scanOverlaps };
