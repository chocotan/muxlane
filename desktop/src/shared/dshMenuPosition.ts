type AnchorBounds = Pick<DOMRect, "left" | "right" | "top" | "bottom">;

export function positionDshMenu(
  anchor: AnchorBounds,
  width: number,
  height: number,
  viewportWidth: number,
  viewportHeight: number,
  alignEnd = false,
) {
  const margin = 12;
  const gap = 4;
  width = Math.min(width, Math.max(0, viewportWidth - margin * 2));
  const above = Math.max(0, anchor.top - gap - margin);
  const below = Math.max(0, viewportHeight - anchor.bottom - gap - margin);
  const openAbove = height <= above || above >= below;
  const maxHeight = Math.min(Math.max(0, viewportHeight - margin * 2), openAbove ? above : below);
  const drawnHeight = Math.min(height, maxHeight);
  const left = alignEnd ? anchor.right - width : anchor.left;
  const top = openAbove ? anchor.top - gap - drawnHeight : anchor.bottom + gap;
  return {
    left: Math.max(margin, Math.min(left, viewportWidth - margin - width)),
    top: Math.max(margin, Math.min(top, viewportHeight - margin - drawnHeight)),
    width,
    maxHeight,
  };
}

function installDshMenuPositioning(place: typeof positionDshMenu) {
  if (document.documentElement.dataset.muxlaneDshMenus) return;
  document.documentElement.dataset.muxlaneDshMenus = "1";
  const selector = '[role="menu"][data-menu-material][data-anchor-side="top"]';
  const backingSelector = "[data-menu-backing]";
  const menus = new Set<HTMLElement>();
  const backings = new Set<HTMLElement>();
  const anchorCache = new Map<string, HTMLElement>();
  const roundedAnchors = new WeakSet<HTMLElement>();
  const menuMetrics = new WeakMap<HTMLElement, { width: number; height: number }>();
  const menuPositions = new WeakMap<HTMLElement, string>();
  const remeasure = new WeakSet<HTMLElement>();
  let frame = 0;

  const findAnchor = (name: string) => {
    const cached = anchorCache.get(name);
    if (
      cached &&
      cached.isConnected &&
      cached.style.getPropertyValue("anchor-name").split(/[\s,]+/).includes(name)
    ) {
      return cached;
    }
    anchorCache.delete(name);
    for (const el of document.querySelectorAll<HTMLElement>('[style*="anchor-name"]')) {
      if (el.style.getPropertyValue("anchor-name").split(/[\s,]+/).includes(name)) {
        anchorCache.set(name, el);
        return el;
      }
    }
    return null;
  };

  const update = () => {
    frame = 0;
    for (const menu of Array.from(menus)) {
      if (!menu.isConnected || !menu.matches(selector)) {
        menus.delete(menu);
        continue;
      }
      const name = menu.style.getPropertyValue("position-anchor").trim();
      if (!name) continue;
      const anchor = findAnchor(name);
      if (!anchor || anchor.closest("[hidden], [inert]") || getComputedStyle(anchor).visibility === "hidden") continue;
      const bounds = anchor.getBoundingClientRect();
      if (bounds.width === 0 || bounds.height === 0) continue;
      if (!roundedAnchors.has(anchor)) {
        roundedAnchors.add(anchor);
        anchor.style.borderRadius = "0";
        for (const trigger of anchor.querySelectorAll<HTMLElement>("button")) trigger.style.borderRadius = "0";
      }
      let metrics = menuMetrics.get(menu);
      if (!metrics || remeasure.has(menu)) {
        remeasure.delete(menu);
        menu.style.removeProperty("width");
        menu.style.removeProperty("max-height");
        const rect = menu.getBoundingClientRect();
        metrics = { width: rect.width, height: rect.height };
        menuMetrics.set(menu, metrics);
      }
      const position = place(bounds, metrics.width, metrics.height, innerWidth, innerHeight, menu.dataset.anchorAlign === "end");
      const key = `${position.left},${position.top},${position.width},${position.maxHeight},${metrics.height}`;
      if (menuPositions.get(menu) === key) continue;
      menuPositions.set(menu, key);
      // Avoid depending on CSS anchor fallback inside the embedded view.
      for (const [property, value] of Object.entries({
        position: "fixed", top: `${position.top}px`, left: `${position.left}px`, right: "auto", bottom: "auto",
        width: `${position.width}px`, "max-height": `${position.maxHeight}px`,
        "align-self": "start", "justify-self": "start", "position-try-fallbacks": "none", "border-radius": "0",
      })) menu.style.setProperty(property, value, "important");
      for (const row of menu.querySelectorAll<HTMLElement>('[role="menuitem"]')) row.style.borderRadius = "0";
    }
    for (const backing of Array.from(backings)) {
      if (!backing.isConnected) backings.delete(backing);
      else backing.style.borderRadius = "0";
    }
    if (menus.size === 0) {
      anchorCache.clear();
      backings.clear();
    }
  };

  const schedule = () => {
    if (!frame) frame = requestAnimationFrame(update);
  };
  const scheduleIfOpen = () => {
    if (menus.size > 0) schedule();
  };
  const onResize = () => {
    if (menus.size === 0) return;
    for (const menu of menus) remeasure.add(menu);
    schedule();
  };
  const remember = (root: Element) => {
    if (root.matches(selector)) menus.add(root as HTMLElement);
    if (root.matches(backingSelector)) backings.add(root as HTMLElement);
    for (const menu of root.querySelectorAll(selector)) menus.add(menu as HTMLElement);
    for (const backing of root.querySelectorAll(backingSelector)) backings.add(backing as HTMLElement);
  };

  // Large transcripts stream thousands of text/DOM updates. Keep observing
  // childList only, and inspect added subtrees instead of scanning the document
  // on every mutation; full anchor scans happen at most once per open menu.
  new MutationObserver((records) => {
    for (const record of records) {
      for (const node of record.addedNodes) {
        if (node.nodeType === 1) remember(node as Element);
      }
      if (menus.size > 0) {
        for (const menu of menus) {
          if (menu === record.target || menu.contains(record.target)) remeasure.add(menu);
        }
      }
    }
    if (menus.size > 0) schedule();
  }).observe(document.body, { childList: true, subtree: true });
  window.addEventListener("resize", onResize);
  window.addEventListener("scroll", scheduleIfOpen, true);
  document.addEventListener("visibilitychange", scheduleIfOpen);
  if (document.querySelector(selector)) {
    for (const menu of document.querySelectorAll<HTMLElement>(selector)) menus.add(menu);
    for (const backing of document.querySelectorAll<HTMLElement>(backingSelector)) backings.add(backing);
    schedule();
  }
}

export const DSH_MENU_POSITIONING_SCRIPT = `(${installDshMenuPositioning.toString()})(${positionDshMenu.toString()});`;
