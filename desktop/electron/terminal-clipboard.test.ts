import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { describe, expect, it, vi } from "vitest";
import type { HostConnectionContext } from "./host-manager";
import { readTerminalClipboard } from "./terminal-clipboard";

const local: HostConnectionContext = {
  host: { id: "local", name: "local", kind: "local", target: "" },
};
const remote: HostConnectionContext = {
  host: { id: "test", name: "test", kind: "ssh", target: "test.invalid" },
  destination: "test.invalid",
};
const bytes = Buffer.from([0x89, 0x50, 0x4e, 0x47, 13, 10, 0, 255]);

function clipboard(text: string, png?: Buffer) {
  return {
    readText: () => text,
    readImage: () => ({ isEmpty: () => !png, toPNG: () => png } as Electron.NativeImage),
  };
}

describe("terminal clipboard", () => {
  it("preserves normal text paste and returns empty for an image-only read without an image", async () => {
    expect(await readTerminalClipboard(clipboard("a\nb", bytes), local, false)).toBe("a\nb");
    expect(await readTerminalClipboard(clipboard("a\nb"), local, true)).toBe("");
    expect(await readTerminalClipboard(clipboard(""), local, false)).toBe("");
  });

  it("writes a private PNG for a local paste", async () => {
    const file = await readTerminalClipboard(clipboard("", bytes), local, false);
    try {
      expect(file).toMatch(/^\/tmp\/muxlane-paste-image_[a-f0-9-]+\.png$/);
      expect((await fs.stat(file)).mode & 0o777).toBe(0o600);
      expect(await fs.readFile(file)).toEqual(bytes);
    } finally {
      await fs.unlink(file);
    }
  });

  it("streams bytes over SSH and never returns a path on upload failure", async () => {
    const dir = await fs.mkdtemp(path.join(os.tmpdir(), "muxlane-clipboard-"));
    const ssh = path.join(dir, "ssh");
    vi.stubEnv("XDG_DATA_HOME", dir);
    vi.stubEnv("PATH", `${dir}:${process.env.PATH}`);
    try {
      // Run only the remote script with the real stdin pipe, without a network connection.
      const stub = '#!/bin/sh\nfor arg do script=$arg; done\n';
      await fs.writeFile(ssh, stub + 'exec sh -c "$script"\n', { mode: 0o700 });
      const file = await readTerminalClipboard(clipboard("", bytes), remote, true);
      try {
        expect(await fs.readFile(file)).toEqual(bytes);
        expect((await fs.stat(file)).mode & 0o777).toBe(0o600);
      } finally {
        await fs.unlink(file);
      }
      await fs.writeFile(ssh, stub + 'head -c 2 | sh -c "$script"\n');
      await expect(readTerminalClipboard(clipboard("", bytes), remote, false)).rejects.toThrow();
      await fs.writeFile(ssh, "#!/bin/sh\nexit 1\n");
      await expect(readTerminalClipboard(clipboard("", bytes), remote, false)).rejects.toThrow();
    } finally {
      vi.unstubAllEnvs();
      await fs.rm(dir, { recursive: true, force: true });
    }
  });

  it("does not substitute a local path for a socket host", async () => {
    const socket = { host: { ...remote.host, kind: "socket" as const } };
    await expect(readTerminalClipboard(clipboard("", bytes), socket, false)).rejects.toThrow(/Socket/);
  });
});
