import { Methods } from "./protocol";

function subscriptionId(value: unknown): string | undefined {
  if (!value || typeof value !== "object") return undefined;
  const { sub_id } = value as { sub_id?: unknown };
  return typeof sub_id === "string" ? sub_id : undefined;
}

export class PageSubscriptions {
  private generation = 0;
  private readonly subscriptions = new Map<string, Set<string>>([
    [Methods.TERM_UNSUBSCRIBE, new Set()],
    [Methods.CHAT_UNSUBSCRIBE, new Set()],
  ]);

  constructor(private readonly rpc: (method: string, params: unknown) => Promise<unknown>) {}

  async call(method: string, params: unknown): Promise<unknown> {
    const generation = this.generation;
    const result = await this.rpc(method, params);
    const unsubscribeMethod = method === Methods.TERM_SUBSCRIBE
      ? Methods.TERM_UNSUBSCRIBE
      : method === Methods.CHAT_SUBSCRIBE
        ? Methods.CHAT_UNSUBSCRIBE
        : undefined;

    if (unsubscribeMethod) {
      const subId = subscriptionId(result);
      if (subId !== undefined) {
        // A discarded document can finish subscribing after its navigation cleanup.
        if (generation !== this.generation) {
          this.unsubscribe(unsubscribeMethod, subId);
        } else {
          this.subscriptions.get(unsubscribeMethod)?.add(subId);
        }
      }
    } else {
      const subId = subscriptionId(params);
      if (subId !== undefined) this.subscriptions.get(method)?.delete(subId);
    }
    return result;
  }

  onNavigation(details: { isMainFrame: boolean; isSameDocument: boolean }): void {
    if (details.isMainFrame && !details.isSameDocument) this.clear();
  }

  clear(): void {
    this.generation += 1;
    for (const [method, subIds] of this.subscriptions) {
      for (const subId of subIds) this.unsubscribe(method, subId);
      subIds.clear();
    }
  }

  private unsubscribe(method: string, subId: string): void {
    void this.rpc(method, { sub_id: subId }).catch(() => {
      // A closed socket already releases its connection-scoped subscriptions.
    });
  }
}
