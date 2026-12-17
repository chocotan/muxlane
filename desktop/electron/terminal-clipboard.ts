import { randomUUID } from "node:crypto";
import fs from "node:fs/promises";
import { execSshScript, shQuote, type HostConnectionContext } from "./host-manager";

export async function readTerminalClipboard(
  clipboard: Pick<Electron.Clipboard, "readText" | "readImage">,
  { host, password, destination }: HostConnectionContext,
  imageOnly: boolean,
): Promise<string> {
  if (!imageOnly) {
    const text = clipboard.readText();
    if (text) return text;
  }
  const image = clipboard.readImage();
  if (image.isEmpty()) return "";
  const png = image.toPNG();
  if (!png.length) throw new Error("无法读取剪贴板图片");

  // Only paste a locally generated, shell-safe path, never SSH stdout.
  const file = `/tmp/muxlane-paste-image_${randomUUID()}.png`;
  if (host.kind === "local") {
    const handle = await fs.open(file, "wx", 0o600);
    try {
      await handle.writeFile(png);
    } catch (err) {
      await fs.unlink(file).catch(() => {});
      throw err;
    } finally {
      await handle.close();
    }
  } else if (host.kind === "ssh" && destination) {
    const script = `umask 077
set -C
exec 3>${file} || exit 1
trap 'rm -f ${file}' EXIT
cat >&3 && test "$(wc -c < ${file})" -eq ${png.length} && trap - EXIT`;
    await execSshScript(host, password, destination, `sh -c ${shQuote(script)}`, 60_000, png);
  } else {
    throw new Error("当前 Socket 连接不支持粘贴图片");
  }
  return file;
}
