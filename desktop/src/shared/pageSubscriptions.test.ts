import { describe, expect, it, vi } from "vitest";
import { PageSubscriptions } from "./pageSubscriptions";
import { Methods } from "./protocol";

type Rpc = (method: string, params: unknown) => Promise<unknown>;
const navigation = { isMainFrame: true, isSameDocument: false };

describe.each([
  { subscribe: Methods.TERM_SUBSCRIBE, unsubscribe: Methods.TERM_UNSUBSCRIBE },
  { subscribe: Methods.CHAT_SUBSCRIBE, unsubscribe: Methods.CHAT_UNSUBSCRIBE },
])("PageSubscriptions ($subscribe)", ({ subscribe, unsubscribe }) => {
  it("keeps only the newest document's subscriptions across repeated navigations", async () => {
    const active = new Set<string>();
    let nextId = 0;
    const rpc = vi.fn(async (method: string, params: unknown) => {
      if (method === subscribe) {
        const sub_id = `sub-${++nextId}`;
        active.add(sub_id);
        return { sub_id };
      }
      expect(method).toBe(unsubscribe);
      active.delete((params as { sub_id: string }).sub_id);
      return { ok: true };
    });
    const subscriptions = new PageSubscriptions(rpc);

    for (let page = 0; page < 3; page += 1) {
      subscriptions.onNavigation(navigation);
      // Multiple subscriptions for the same agent in one document remain valid.
      const first = await subscriptions.call(subscribe, { agent: "same-agent" });
      const second = await subscriptions.call(subscribe, { agent: "same-agent" });
      expect(active).toEqual(new Set([
        (first as { sub_id: string }).sub_id,
        (second as { sub_id: string }).sub_id,
      ]));
    }
    subscriptions.clear();
    subscriptions.clear();
    expect(active.size).toBe(0);
    expect(rpc.mock.calls.filter(([method]) => method === unsubscribe)).toHaveLength(6);
  });

  it("unsubscribes late results without adding them to the new document", async () => {
    let resolve!: (value: unknown) => void;
    const pendingResult = new Promise((res) => { resolve = res; });
    const rpc = vi.fn<Rpc>().mockReturnValueOnce(pendingResult).mockResolvedValue({ ok: true });
    const subscriptions = new PageSubscriptions(rpc);
    const oldRequest = subscriptions.call(subscribe, { agent: "same-agent" });
    subscriptions.onNavigation(navigation);
    subscriptions.onNavigation(navigation);

    const current = { sub_id: "current" };
    rpc.mockResolvedValueOnce(current);
    expect(await subscriptions.call(subscribe, { agent: "same-agent" })).toBe(current);
    const stale = { sub_id: "stale", replay_b64: "unchanged", history: { seq: 7 } };
    resolve(stale);
    expect(await oldRequest).toBe(stale);
    expect(rpc.mock.calls.filter(([method]) => method === unsubscribe)).toEqual([
      [unsubscribe, { sub_id: "stale" }],
    ]);

    subscriptions.clear();
    expect(rpc.mock.calls.filter(([method]) => method === unsubscribe)).toEqual([
      [unsubscribe, { sub_id: "stale" }],
      [unsubscribe, { sub_id: "current" }],
    ]);
  });

  it("removes successful explicit unsubscribes and preserves their params/result", async () => {
    const result = { ok: true, extra: "unchanged" };
    const rpc = vi.fn<Rpc>().mockResolvedValueOnce({ sub_id: "explicit" }).mockResolvedValue(result);
    const subscriptions = new PageSubscriptions(rpc);
    await subscriptions.call(subscribe, { agent: "a" });
    const params = { sub_id: "explicit", extra: "unchanged" };
    expect(await subscriptions.call(unsubscribe, params)).toBe(result);
    expect(rpc.mock.calls[1][1]).toBe(params);
    subscriptions.clear();
    expect(rpc).toHaveBeenCalledTimes(2);
  });

  it("preserves explicit unsubscribe failures and retains cleanup responsibility", async () => {
    const error = new Error("unsubscribe failed");
    const rpc = vi.fn<Rpc>().mockResolvedValueOnce({ sub_id: "retry" })
      .mockRejectedValueOnce(error).mockResolvedValue({ ok: true });
    const subscriptions = new PageSubscriptions(rpc);
    await subscriptions.call(subscribe, {});
    await expect(subscriptions.call(unsubscribe, { sub_id: "retry" })).rejects.toBe(error);
    subscriptions.clear();
    expect(rpc.mock.calls.slice(1)).toEqual([
      [unsubscribe, { sub_id: "retry" }],
      [unsubscribe, { sub_id: "retry" }],
    ]);
  });

  it.each([
    { isMainFrame: true, isSameDocument: true },
    { isMainFrame: false, isSameDocument: false },
    { isMainFrame: false, isSameDocument: true },
  ])("ignores same-document/subframe navigation: %j", async (details) => {
    const rpc = vi.fn<Rpc>().mockResolvedValueOnce({ sub_id: "retained" }).mockResolvedValue({ ok: true });
    const subscriptions = new PageSubscriptions(rpc);
    const pending = subscriptions.call(subscribe, {});
    subscriptions.onNavigation(details);
    await pending;
    expect(rpc).toHaveBeenCalledTimes(1);
    subscriptions.clear();
    expect(rpc).toHaveBeenLastCalledWith(unsubscribe, { sub_id: "retained" });
  });
});

it("cleans both subscription kinds on renderer/window teardown, including pending responses", async () => {
  const rpc = vi.fn<Rpc>().mockResolvedValueOnce({ sub_id: "term" })
    .mockResolvedValueOnce({ sub_id: "chat" }).mockRejectedValue(new Error("socket closed"));
  const subscriptions = new PageSubscriptions(rpc);
  await subscriptions.call(Methods.TERM_SUBSCRIBE, {});
  const pending = subscriptions.call(Methods.CHAT_SUBSCRIBE, {});
  subscriptions.clear();
  expect(await pending).toEqual({ sub_id: "chat" });
  subscriptions.clear();
  expect(rpc.mock.calls.slice(2)).toEqual([
    [Methods.TERM_UNSUBSCRIBE, { sub_id: "term" }],
    [Methods.CHAT_UNSUBSCRIBE, { sub_id: "chat" }],
  ]);
});

it.each(["state.list", "term.input", "events.subscribe", "custom.method"])(
  "passes ordinary RPC params and results through: %s", async (method) => {
    const params = { sub_id: "not-owned", arbitrary: [1, null, false] };
    const result = { sub_id: "not-a-page-subscription", data: ["unchanged"] };
    const rpc = vi.fn<Rpc>().mockResolvedValue(result);
    const subscriptions = new PageSubscriptions(rpc);
    expect(await subscriptions.call(method, params)).toBe(result);
    subscriptions.clear();
    expect(rpc).toHaveBeenCalledExactlyOnceWith(method, params);
    expect(rpc.mock.calls[0][1]).toBe(params);
  },
);

it.each([null, undefined, false, "unexpected", {}, { sub_id: 42 }])(
  "passes malformed subscription results through without tracking them: %j", async (result) => {
    const rpc = vi.fn<Rpc>().mockResolvedValue(result);
    const subscriptions = new PageSubscriptions(rpc);
    expect(await subscriptions.call(Methods.TERM_SUBSCRIBE, {})).toBe(result);
    subscriptions.clear();
    expect(rpc).toHaveBeenCalledTimes(1);
  },
);

it.each(["state.list", Methods.TERM_SUBSCRIBE, Methods.CHAT_SUBSCRIBE])(
  "preserves RPC errors: %s", async (method) => {
    const error = new Error("original RPC error");
    const rpc = vi.fn<Rpc>().mockRejectedValue(error);
    const subscriptions = new PageSubscriptions(rpc);
    await expect(subscriptions.call(method, null)).rejects.toBe(error);
    subscriptions.clear();
    expect(rpc).toHaveBeenCalledExactlyOnceWith(method, null);
  },
);
