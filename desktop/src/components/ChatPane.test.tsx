import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { defaultChatMeta } from "../shared/timeline";
import { ChatPane } from "./ChatPane";
import { MessageUsageFooter } from "./ChatStatsBar";

describe("chat details", () => {
  it("shows Pi write contents and path without requiring an expansion click", () => {
    const html = renderToStaticMarkup(
      <ChatPane
        agentId="pi-test"
        theme="light"
        timeline={{
          agent: "pi-test", seq: 1, meta: defaultChatMeta(), pending_approvals: [],
          entries: [{
            type: "tool_call", id: "write-1", call_id: "write-1", name: "write", kind: "write", state: "completed",
            input: { path: "src/example.ts", content: "export const answer = 42;\n" },
            diff: { path: "src/example.ts", old_text: "", new_text: "export const answer = 42;\n" },
            locations: [], is_error: false, created_at_ms: 1000,
          }],
        }}
        onSend={async () => {}}
        onAbort={() => {}}
        onApprove={() => {}}
        onConfigure={() => {}}
      />,
    );
    expect(html).toContain('aria-expanded="true"');
    expect(html).toContain("src/example.ts");
    expect(html).toContain("export const answer = 42;");
  });

  it("uses the complete request duration including the wait before the first token", () => {
    const html = renderToStaticMarkup(
      <MessageUsageFooter usage={{
        input_tokens: 100, output_tokens: 200, total_tokens: 300,
        cache_read_tokens: 0, cache_write_tokens: 0, reasoning_tokens: 0,
        duration_ms: 10000, ttft_ms: 9000,
      }} />,
    );
    expect(html).toContain("20.0 tok/s");
    expect(html).toContain("请求发起至结束 10.0s");
    expect(html).not.toContain("200 tok/s");
  });
});
