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
  let frame = 0;
  const update = () => {
    frame = 0;
    const anchors = Array.from(document.querySelectorAll<HTMLElement>('[style*="anchor-name"]'));
    for (const menu of document.querySelectorAll<HTMLElement>(selector)) {
      const name = menu.style.getPropertyValue("position-anchor").trim();
      if (!name) continue;
      const anchor = anchors.find((el) => el.style.getPropertyValue("anchor-name").split(/[\s,]+/).includes(name));
      if (!anchor || anchor.closest("[hidden], [inert]") || getComputedStyle(anchor).visibility === "hidden") continue;
      const bounds = anchor.getBoundingClientRect();
      if (bounds.width === 0 || bounds.height === 0) continue;
      anchor.style.borderRadius = "0";
      for (const trigger of anchor.querySelectorAll<HTMLElement>("button")) trigger.style.borderRadius = "0";
      menu.style.removeProperty("width");
      menu.style.removeProperty("max-height");
      const size = menu.getBoundingClientRect();
      const position = place(bounds, size.width, size.height, innerWidth, innerHeight, menu.dataset.anchorAlign === "end");
      // Avoid depending on CSS anchor fallback inside the embedded view.
      for (const [property, value] of Object.entries({
        position: "fixed", top: `${position.top}px`, left: `${position.left}px`, right: "auto", bottom: "auto",
        width: `${position.width}px`, "max-height": `${position.maxHeight}px`,
        "align-self": "start", "justify-self": "start", "position-try-fallbacks": "none", "border-radius": "0",
      })) menu.style.setProperty(property, value, "important");
      for (const row of menu.querySelectorAll<HTMLElement>('[role="menuitem"]')) row.style.borderRadius = "0";
      for (const backing of document.querySelectorAll<HTMLElement>("[data-menu-backing]")) backing.style.borderRadius = "0";
    }
  };
  const schedule = () => {
    if (!frame && document.querySelector(selector)) frame = requestAnimationFrame(update);
  };
  new MutationObserver(schedule).observe(document.body, { childList: true, characterData: true, subtree: true });
  window.addEventListener("resize", schedule);
  window.addEventListener("scroll", schedule, true);
  document.addEventListener("visibilitychange", schedule);
  schedule();
}

export const DSH_MENU_POSITIONING_SCRIPT = `(${installDshMenuPositioning.toString()})(${positionDshMenu.toString()});`;
