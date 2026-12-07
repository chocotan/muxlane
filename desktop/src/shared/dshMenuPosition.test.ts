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
