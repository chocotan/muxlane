import { runInNewContext } from "node:vm";
import { describe, expect, it, vi } from "vitest";
import { DSH_MENU_POSITIONING_SCRIPT, positionDshMenu } from "./dshMenuPosition";

describe("dsh embedded permission menu placement", () => {
  it("opens above a bottom toolbar and keeps the whole menu on screen", () => {
    const result = positionDshMenu({ left: 200, right: 300, top: 540, bottom: 568 }, 144, 110, 960, 600);
    expect(result).toMatchObject({ left: 200, top: 426, width: 144 });
  });

  it("opens below when the trigger is too near the top", () => {
    const result = positionDshMenu({ left: 200, right: 300, top: 20, bottom: 48 }, 144, 110, 960, 600);
    expect(result.top).toBe(52);
  });

  it("keeps a wide menu inside the right edge and limits a tall list", () => {
    const result = positionDshMenu({ left: 285, right: 315, top: 230, bottom: 258 }, 360, 500, 320, 300);
    expect(result.left).toBe(12);
    expect(result.width).toBe(296);
    expect(result.maxHeight).toBe(214);
    expect(result.top).toBe(12);
  });

  it("preserves end alignment", () => {
    const result = positionDshMenu({ left: 200, right: 300, top: 540, bottom: 568 }, 144, 110, 960, 600, true);
    expect(result.left).toBe(156);
  });


  it("does not scan the document on large transcript mutations without an open menu", () => {
    let observerCallback: ((records: Array<{ addedNodes: unknown[] }>) => void) | null = null;
    let rafCallback: (() => void) | null = null;
    let rafCalls = 0;
    const querySelector = vi.fn(() => null);
    const querySelectorAll = vi.fn(() => []);
    const listeners = new Map<string, () => void>();
    const context = {
      document: {
        documentElement: { dataset: {} as Record<string, string> },
        body: {},
        querySelector,
        querySelectorAll,
        addEventListener: (name: string, cb: () => void) => listeners.set(name, cb),
      },
      window: {
        addEventListener: (name: string, cb: () => void) => listeners.set(name, cb),
      },
      innerWidth: 960,
      innerHeight: 600,
      requestAnimationFrame: (cb: () => void) => {
        rafCallback = cb;
        rafCalls += 1;
        return rafCalls;
      },
      MutationObserver: class {
        constructor(cb: (records: Array<{ addedNodes: unknown[] }>) => void) {
          observerCallback = cb;
        }
        observe() {}
      },
    };
    runInNewContext(DSH_MENU_POSITIONING_SCRIPT, context);
    expect(observerCallback).not.toBeNull();
    expect(querySelector).toHaveBeenCalledTimes(1);

    listeners.get("scroll")?.();
    observerCallback!([{ addedNodes: [{ nodeType: 3 }] }]);
    const plain = {
      nodeType: 1,
      matches: vi.fn(() => false),
      querySelectorAll: vi.fn(() => []),
    };
    observerCallback!([{ addedNodes: [plain] }]);
    expect(querySelectorAll).not.toHaveBeenCalled();
    expect(rafCalls).toBe(0);

    const menu = {
      nodeType: 1,
      isConnected: false,
      matches: vi.fn((selector: string) => selector.includes('role="menu"')),
      contains: vi.fn(() => false),
      querySelectorAll: vi.fn(() => []),
    };
    observerCallback!([{ addedNodes: [menu] }]);
    expect(rafCalls).toBe(1);
    rafCallback!();
    expect(rafCalls).toBe(1);
    expect(querySelectorAll).not.toHaveBeenCalled();
  });


  it("positions an inserted menu and skips redundant style writes on scroll", () => {
    let observerCallback: ((records: Array<{ addedNodes: unknown[]; target: unknown }>) => void) | null = null;
    let rafCallback: (() => void) | null = null;
    let rafCalls = 0;
    const listeners = new Map<string, () => void>();
    const inlineStyle = (initial: Record<string, string> = {}) => {
      const values = { ...initial };
      return {
        values,
        getPropertyValue: (name: string) => values[name] ?? "",
        setProperty: vi.fn((name: string, value: string) => {
          values[name] = value;
        }),
        removeProperty: (name: string) => {
          delete values[name];
        },
      };
    };
    const row = { style: inlineStyle() };
    const backing = {
      nodeType: 1,
      isConnected: true,
      style: inlineStyle(),
      matches: vi.fn((selector: string) => selector === "[data-menu-backing]"),
      querySelectorAll: vi.fn(() => []),
    };
    const menu = {
      nodeType: 1,
      isConnected: true,
      dataset: {},
      style: inlineStyle({ "position-anchor": "--menu-a" }),
      matches: vi.fn((selector: string) => selector.includes('role="menu"')),
      contains: vi.fn(() => false),
      querySelectorAll: vi.fn((selector: string) => (selector.includes("menuitem") ? [row] : [])),
      getBoundingClientRect: vi.fn(() => ({ width: 144, height: 110 })),
    };
    const anchor = {
      isConnected: true,
      style: inlineStyle({ "anchor-name": "--menu-a" }),
      closest: vi.fn(() => null),
      querySelectorAll: vi.fn(() => []),
      getBoundingClientRect: vi.fn(() => ({ left: 200, right: 300, top: 540, bottom: 568, width: 100, height: 28 })),
    };
    const document = {
      documentElement: { dataset: {} as Record<string, string> },
      body: {},
      querySelector: vi.fn(() => null),
      querySelectorAll: vi.fn((selector: string) => (selector === '[style*="anchor-name"]' ? [anchor] : [])),
      addEventListener: (name: string, cb: () => void) => listeners.set(name, cb),
    };
    const context = {
      document,
      window: { addEventListener: (name: string, cb: () => void) => listeners.set(name, cb) },
      innerWidth: 960,
      innerHeight: 600,
      requestAnimationFrame: (cb: () => void) => {
        rafCallback = cb;
        rafCalls += 1;
        return rafCalls;
      },
      getComputedStyle: () => ({ visibility: "visible" }),
      MutationObserver: class {
        constructor(cb: (records: Array<{ addedNodes: unknown[]; target: unknown }>) => void) {
          observerCallback = cb;
        }
        observe() {}
      },
    };
    runInNewContext(DSH_MENU_POSITIONING_SCRIPT, context);
    observerCallback!([{ addedNodes: [menu, backing], target: document.body }]);
    expect(rafCalls).toBe(1);
    rafCallback!();
    expect(menu.style.values).toMatchObject({
      position: "fixed",
      left: "200px",
      top: "426px",
      width: "144px",
      "border-radius": "0",
    });
    expect((anchor.style as { borderRadius?: string }).borderRadius).toBe("0");
    expect((row.style as { borderRadius?: string }).borderRadius).toBe("0");
    expect((backing.style as { borderRadius?: string }).borderRadius).toBe("0");
    expect(document.querySelectorAll).toHaveBeenCalledTimes(1);
    const writesAfterOpen = menu.style.setProperty.mock.calls.length;

    listeners.get("scroll")?.();
    expect(rafCalls).toBe(2);
    rafCallback!();
    expect(document.querySelectorAll).toHaveBeenCalledTimes(1);
    expect(menu.style.setProperty).toHaveBeenCalledTimes(writesAfterOpen);
  });

  it("installs once per guest document without clicking or changing permissions", () => {
    const observe = vi.fn();
    const windowListener = vi.fn();
    const documentListener = vi.fn();
    const document = {
      documentElement: { dataset: {} as Record<string, string> },
      body: {},
      querySelector: () => null,
      addEventListener: documentListener,
    };
    const context = {
      document,
      window: { addEventListener: windowListener },
      MutationObserver: class { observe = observe; },
    };
    runInNewContext(DSH_MENU_POSITIONING_SCRIPT, context);
    runInNewContext(DSH_MENU_POSITIONING_SCRIPT, context);
    expect(document.documentElement.dataset.muxlaneDshMenus).toBe("1");
    expect(observe).toHaveBeenCalledTimes(1);
    expect(windowListener).toHaveBeenCalledTimes(2);
    expect(documentListener).toHaveBeenCalledWith("visibilitychange", expect.any(Function));
  });
});
