import { describe, expect, it } from "vitest";
import { Terminal } from "@xterm/xterm";
import {
  diacriticIndex,
  fitKittyImage,
  KittyGraphicsScanner,
  registerKittyUnicodeVersion,
  scanKittyViewportPlaceholders,
  sniffEncodedImageMime,
} from "./kittyGraphics";

function bytes(s: string): Uint8Array {
  return new TextEncoder().encode(s);
}

describe("Kitty image aspect ratio", () => {
  it("does not squeeze square images into a non-square cell grid", () => {
    const fitted = fitKittyImage(1080, 1080, 28 * 7.8, 14 * 16.9);
    expect(fitted.width).toBeCloseTo(218.4);
    expect(fitted.height).toBeCloseTo(218.4);
  });

  it("fits landscape and portrait images without stretching", () => {
    const landscape = fitKittyImage(1600, 900, 224, 238);
    expect(landscape.width).toBeCloseTo(224);
    expect(landscape.height).toBeCloseTo(126);
    const portrait = fitKittyImage(900, 1600, 400, 200);
    expect(portrait.width).toBeCloseTo(112.5);
    expect(portrait.height).toBeCloseTo(200);
  });

  it("derives a missing dimension from the original ratio", () => {
    expect(fitKittyImage(400, 200, 80 * 8)).toEqual({ width: 640, height: 320 });
    expect(fitKittyImage(400, 200, undefined, 24 * 17)).toEqual({ width: 816, height: 408 });
    expect(fitKittyImage(400, 200)).toEqual({ width: 400, height: 200 });
  });

  it("keeps the same source ratio when font cell sizes change", () => {
    for (const [cellWidth, cellHeight] of [[8, 17], [7.8, 16.9], [12, 24]]) {
      for (const [width, height] of [[1080, 1080], [1600, 900], [900, 1600]]) {
        const fitted = fitKittyImage(width, height, 28 * cellWidth, 14 * cellHeight);
        expect(fitted.width / fitted.height).toBeCloseTo(width / height);
        expect(fitted.width).toBeLessThanOrEqual(28 * cellWidth + 1e-8);
        expect(fitted.height).toBeLessThanOrEqual(14 * cellHeight + 1e-8);
      }
    }
  });

  it("does not generate non-finite drawing coordinates from invalid sizes", () => {
    expect(fitKittyImage(0, 100, 200, 200)).toEqual({ width: 0, height: 0 });
    expect(fitKittyImage(100, 100, 0, 200)).toEqual({ width: 0, height: 0 });
    expect(fitKittyImage(100, 100, Infinity, Infinity)).toEqual({ width: 0, height: 0 });
  });
});

describe("KittyGraphicsScanner", () => {
  it("strips APC image transmission while preserving surrounding text and chunked m=1 payload", () => {
    const scanner = new KittyGraphicsScanner();
    const b64 = Buffer.from("fake-png-bytes").toString("base64");
    const part1 = b64.slice(0, 8);
    const part2 = b64.slice(8);

    const res1 = scanner.process(bytes(`before\x1b_Ga=t,f=100,i=7,m=1;${part1}\x1b\\mid`));
    expect(new TextDecoder().decode(res1.cleanBytes)).toBe("beforemid");
    expect(res1.updatedImageIds).toEqual([]);

    const res2 = scanner.process(bytes(`\x1b_Gm=0;${part2}\x1b\\after`));
    expect(new TextDecoder().decode(res2.cleanBytes)).toBe("after");
    expect(res2.updatedImageIds).toEqual([7]);
    expect(new TextDecoder().decode(scanner.getImage(7)!.rawBytes)).toBe("fake-png-bytes");
  });

  it("handles tmux-interleaved CSI and charset sequences inside APC without corrupting image payload", () => {
    const scanner = new KittyGraphicsScanner();
    const b64 = Buffer.from("interleaved-ok").toString("base64");
    const seq = `\x1b_Ga=t,f=100,i=9,U=1,c=12,r=6;${b64.slice(0, 6)}\x1b[38;5;9m\x1b(B${b64.slice(6)}\x1b\\`;
    const res = scanner.process(bytes(seq));

    expect(new TextDecoder().decode(res.cleanBytes)).toBe("\x1b[38;5;9m\x1b(B");
    expect(res.updatedImageIds).toEqual([9]);
    expect(scanner.getPlacementSize(9)).toEqual({ cols: 12, rows: 6 });
    expect(new TextDecoder().decode(scanner.getImage(9)!.rawBytes)).toBe("interleaved-ok");
  });

  it("tolerates embedded '=' padding between chunked base64 segments", () => {
    const scanner = new KittyGraphicsScanner();
    const chunkA = Buffer.from("hello").toString("base64"); // aGVsbG8=
    const chunkB = Buffer.from(" world").toString("base64"); // IHdvcmxk
    scanner.process(bytes(`\x1b_Ga=t,f=100,i=12,m=1;${chunkA}\x1b\\`));
    const res = scanner.process(bytes(`\x1b_Gm=0;${chunkB}\x1b\\`));
    expect(res.updatedImageIds).toEqual([12]);
    expect(new TextDecoder().decode(scanner.getImage(12)!.rawBytes)).toBe("hello world");
  });

  it("sniffs PNG, JPEG, GIF, and WebP MIME types for f=100 payloads", () => {
    expect(sniffEncodedImageMime(new Uint8Array([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]))).toBe("image/png");
    expect(sniffEncodedImageMime(new Uint8Array([0xff, 0xd8, 0xff, 0xe0]))).toBe("image/jpeg");
    expect(sniffEncodedImageMime(new Uint8Array([0x47, 0x49, 0x46, 0x38, 0x39, 0x61]))).toBe("image/gif");
    expect(
      sniffEncodedImageMime(
        new Uint8Array([0x52, 0x49, 0x46, 0x46, 0, 0, 0, 0, 0x57, 0x45, 0x42, 0x50]),
      ),
    ).toBe("image/webp");
  });

  it("answers Kitty capability queries (a=q) unless suppressed by q=2", () => {
    const scanner = new KittyGraphicsScanner();
    const r1 = scanner.process(bytes("\x1b_Gi=31,s=1,v=1,a=q,t=d,f=24;AAAA\x1b\\"));
    expect(r1.replies).toEqual(["\x1b_Gi=31;OK\x1b\\"]);

    const r2 = scanner.process(bytes("\x1b_Gi=32,q=2,a=q;AAAA\x1b\\"));
    expect(r2.replies).toEqual([]);
  });

  it("retains other images and placements when deleting one image", () => {
    const scanner = new KittyGraphicsScanner();
    for (const id of [1, 2]) {
      scanner.process(bytes(`\x1b_Ga=t,f=100,i=${id},U=1,c=4,r=2;ZmFrZQ==\x1b\\`));
    }
    const survivor = scanner.getImage(2);
    const res = scanner.process(bytes("\x1b_Ga=d,d=I,i=1;\x1b\\"));
    expect(res.cleared).toBe(true);
    expect(scanner.getImage(1)).toBeUndefined();
    expect(scanner.getImage(2)).toBe(survivor);
    expect(scanner.getPlacementSize(2)).toEqual({ cols: 4, rows: 2 });
    expect(scanner.exportCache().images.map(([id]) => id)).toEqual([2]);
  });

  it("decodes frozen Kitty row/column diacritic indices", () => {
    expect(diacriticIndex(0x305)).toBe(0);
    expect(diacriticIndex(0x30d)).toBe(1);
    expect(diacriticIndex(0x1d244)).toBe(296);
    expect(diacriticIndex(0x41)).toBeUndefined();
  });

  it("registers a Kitty unicode provider with valid xterm charProperties bit packing", () => {
    let registered: {
      version: string;
      wcwidth: (cp: number) => 0 | 1 | 2;
      charProperties: (cp: number, preceding: number) => number;
    } | null = null;
    const fakeTerm = {
      unicode: {
        activeVersion: "6",
        register(p: typeof registered) {
          registered = p;
        },
      },
    };
    registerKittyUnicodeVersion(fakeTerm as never);
    expect(fakeTerm.unicode.activeVersion).toBe("muxlane-kitty");
    expect(registered).not.toBeNull();

    // U+10EEEE: width=1, shouldJoin=false -> (1 << 1) | 0 = 2
    const placeholderProps = registered!.charProperties(0x10eeee, 0);
    expect((placeholderProps >> 1) & 3).toBe(1);
    expect(placeholderProps & 1).toBe(0);

    // First diacritic (row 0 = 0x305) after placeholder: shouldJoin=true, preserves width=1
    const d1Props = registered!.charProperties(0x305, placeholderProps);
    expect(registered!.wcwidth(0x305)).toBe(0);
    expect((d1Props >> 1) & 3).toBe(1);
    expect(d1Props & 1).toBe(1);

    // Second diacritic (col 34 = 0x487, broken under default xterm UnicodeV6): also joins onto cell!
    const d2Props = registered!.charProperties(0x487, d1Props);
    expect(registered!.wcwidth(0x487)).toBe(0);
    expect((d2Props >> 1) & 3).toBe(1);
    expect(d2Props & 1).toBe(1);
  });

  it("keeps tmux placeholder cells and image ids intact when masking their glyphs", async () => {
    const term = new Terminal({ cols: 80, rows: 24, allowProposedApi: true });
    try {
      registerKittyUnicodeVersion(term);
      const scanner = new KittyGraphicsScanner();
      scanner.process(bytes("\x1b_Ga=t,f=100,i=33554474,U=1,c=3,r=1;ZmFrZQ==\x1b\\"));
      // tmux rewrites a cell as each combining mark arrives; col 34 was wide in UnicodeV6.
      const grid = [0x486, 0x487, 0x592].map((col) =>
        `\x1b[38;2;0;0;42m\u{10eeee}\b\u{10eeee}\u0305\b\u{10eeee}\u0305${String.fromCodePoint(col)}\u030e`,
      ).join("");
      for (let pass = 0; pass < 2; pass++) {
        if (pass > 0) term.reset();
        await new Promise<void>((resolve) => term.write(grid, resolve));
        const line = term.buffer.active.getLine(0)!;
        expect([0, 1, 2].map((col) => line.getCell(col)!.getWidth())).toEqual([1, 1, 1]);
        expect(line.getCell(3)!.getChars()).toBe("");
        const before = scanKittyViewportPlaceholders(term, scanner);
        expect(before.orphans).toEqual([]);
        expect(before.slices).toEqual([expect.objectContaining({ imageId: 33554474, spanCols: 3 })]);
        const marker = term.registerMarker(0);
        term.registerDecoration({ marker, width: 3, foregroundColor: "#faf9f6", backgroundColor: "#faf9f6", layer: "top" });
        expect(line.getCell(0)!.getFgColor()).toBe(42);
        expect(scanKittyViewportPlaceholders(term, scanner)).toEqual(before);
        marker.dispose();
      }
    } finally {
      term.dispose();
    }
  });
});
