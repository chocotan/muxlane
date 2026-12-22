import { afterEach, describe, expect, it, vi } from "vitest";

vi.stubGlobal("self", globalThis);
const { readTerminalPasteText } = await import("./TerminalPane");

afterEach(() => {
  vi.unstubAllGlobals();
});

describe("terminal paste source", () => {
  it.each(["paste", "ctrl-v"] as const)("%s reads text instead of requesting image-only content", async (source) => {
    const readTerminalClipboard = vi.fn(async (_hostId: string, imageOnly: boolean) =>
      imageOnly ? "" : "plain text",
    );
    vi.stubGlobal("window", { muxlane: { readTerminalClipboard } });

    await expect(readTerminalPasteText("remote-1", source)).resolves.toBe("plain text");
    expect(readTerminalClipboard).toHaveBeenCalledWith("remote-1", false);
  });

  it("keeps native image paste image-only", async () => {
    const readTerminalClipboard = vi.fn(async (_hostId: string, imageOnly: boolean) => {
      if (!imageOnly) throw new Error("image paste must not read text");
      return "/tmp/muxlane-paste-image.png";
    });
    vi.stubGlobal("window", { muxlane: { readTerminalClipboard } });

    await expect(readTerminalPasteText("remote-1", "image")).resolves.toBe(
      "/tmp/muxlane-paste-image.png",
    );
    expect(readTerminalClipboard).toHaveBeenCalledWith("remote-1", true);
  });

  it("uses the browser text fallback for Ctrl+V when the Electron bridge is unavailable", async () => {
    const readText = vi.fn(async () => "browser text");
    vi.stubGlobal("window", { muxlane: {} });
    vi.stubGlobal("navigator", { clipboard: { readText } });

    await expect(readTerminalPasteText("local", "ctrl-v")).resolves.toBe("browser text");
    expect(readText).toHaveBeenCalledOnce();
  });
});
