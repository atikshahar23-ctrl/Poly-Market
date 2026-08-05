/**
 * Drives the /api/overlay/commentary route against a mock Anthropic endpoint
 * and a mock exchange, so the whole path — analysis → prompt → SDK →
 * structured-output parse → clamp → HTTP response — runs for real without
 * needing a live API key or network.
 *
 * Run with the api-server already built (pnpm run build).
 */
import http from "node:http";

const PORT = 8793;
const ANTHROPIC_PORT = 8794;

let lastRequest = null;
let mode = "ok";

// ---- mock Anthropic /v1/messages ----
const anthropic = http.createServer((req, res) => {
  let body = "";
  req.on("data", (c) => (body += c));
  req.on("end", () => {
    lastRequest = JSON.parse(body || "{}");
    if (mode === "refusal") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({
        id: "msg_1", type: "message", role: "assistant", model: "claude-opus-5",
        content: [], stop_reason: "refusal",
        stop_details: { type: "refusal", category: "cyber", explanation: "declined" },
        usage: { input_tokens: 10, output_tokens: 0 },
      }));
      return;
    }
    if (mode === "error") { res.writeHead(500).end("{}"); return; }
    const payload = {
      commentary: "המחיר נצמד לרצועה העליונה של בולינגר ו-RSI ב-100 — תנועה חזקה אבל מתוחה.",
      signal: "watch",
      // deliberately out of range to prove the clamp runs
      confidence: mode === "clamp" ? 1.9 : 0.62,
      reasoning: "מגמה עולה עם EMA מסודרים, אבל RSI רווי — עדיף להמתין לתיקון.",
    };
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({
      id: "msg_1", type: "message", role: "assistant", model: "claude-opus-5",
      content: [{ type: "text", text: JSON.stringify(payload) }],
      stop_reason: "end_turn",
      usage: { input_tokens: 900, output_tokens: 120 },
    }));
  });
});
await new Promise((r) => anthropic.listen(ANTHROPIC_PORT, r));

// ---- mock exchange klines ----
const BASE = 100000;
const exchange = http.createServer((req, res) => {
  if (req.url.includes("/api/v3/klines")) {
    const rows = [];
    let px = BASE;
    for (let i = 0; i < 200; i++) {
      const o = px; px *= 1.004;
      rows.push([1700000000000 + i * 900000, String(o), String(Math.max(o, px) * 1.001),
                 String(Math.min(o, px) * 0.999), String(px), "5", 0, "0", 0, "0", "0", "0"]);
    }
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify(rows));
    return;
  }
  res.writeHead(404).end("{}");
});
await new Promise((r) => exchange.listen(PORT, r));

let pass = 0, fail = 0;
const check = (name, ok, detail = "") => {
  if (ok) { pass++; console.log(`  ✅ ${name}${detail ? "  " + detail : ""}`); }
  else { fail++; console.log(`  ❌ ${name}${detail ? "  " + detail : ""}`); }
};

const API = "http://127.0.0.1:8791/api/overlay/commentary";
const post = (b) => fetch(API, { method: "POST", headers: { "content-type": "application/json" }, body: JSON.stringify(b) });

console.log("\n=== 1. happy path ===");
let r = await post({ symbol: "BTCUSDT", interval: "15m" });
let j = await r.json();
check("HTTP 200", r.status === 200, `got ${r.status}`);
check("signal is one of the four", ["buy", "sell", "hold", "watch"].includes(j.signal), `signal=${j.signal}`);
check("commentary present (Hebrew)", typeof j.commentary === "string" && j.commentary.length > 10);
check("confidence in [0,1]", j.confidence >= 0 && j.confidence <= 1, `${j.confidence}`);
check("analysis attached for the overlay to draw", !!j.analysis && j.analysis.levels.length >= 0,
  `trend=${j.analysis?.trend} rsi=${j.analysis?.indicators?.rsi?.toFixed(1)}`);

console.log("\n=== 2. the request we actually send to Claude ===");
check("model is claude-opus-5", lastRequest.model === "claude-opus-5", lastRequest.model);
check("structured output schema enforced, not prose-requested",
  lastRequest.output_config?.format?.type === "json_schema");
check("schema pins the signal enum",
  JSON.stringify(lastRequest.output_config.format.schema).includes('"buy","sell","hold","watch"'));
check("no assistant prefill (400s on current models)",
  !lastRequest.messages.some((m) => m.role === "assistant"));
check("effort set low for a live overlay", lastRequest.output_config?.effort === "low",
  lastRequest.output_config?.effort);
check("prompt carries real measurements, not an image",
  /RSI|בולינגר|MACD/.test(lastRequest.messages[0].content));
console.log("\n  --- prompt sent to the model ---");
console.log(lastRequest.messages[0].content.split("\n").map((l) => "    " + l).join("\n"));

console.log("\n=== 3. previous commentary is passed so it doesn't repeat itself ===");
await post({ symbol: "BTCUSDT", interval: "15m", previous: { commentary: "שוק שקט", signal: "hold", confidence: 0.3, reasoning: "x" } });
check("previous line included in the prompt", lastRequest.messages[0].content.includes("שוק שקט"));

console.log("\n=== 4. confidence is clamped ===");
mode = "clamp";
j = await (await post({ symbol: "BTCUSDT", interval: "15m" })).json();
check("model returned 1.9 → clamped to 1", j.confidence === 1, `${j.confidence}`);
mode = "ok";

console.log("\n=== 5. bad input rejected before reaching the model ===");
const before = lastRequest;
r = await post({ symbol: "../etc/passwd", interval: "15m" });
check("HTTP 400 on a bad symbol", r.status === 400, `got ${r.status}`);
check("no model call was made", lastRequest === before);

console.log("\n=== 6. upstream failure degrades, does not crash ===");
mode = "error";
r = await post({ symbol: "BTCUSDT", interval: "15m" });
check("HTTP 502 with a clean message", r.status === 502, `got ${r.status} ${JSON.stringify(await r.json())}`);
mode = "ok";
r = await post({ symbol: "BTCUSDT", interval: "15m" });
check("recovers on the next request", r.status === 200, `got ${r.status}`);

console.log(`\n${fail === 0 ? "ALL PASS" : "FAILURES"} — ${pass} passed, ${fail} failed\n`);
anthropic.close(); exchange.close();
process.exit(fail === 0 ? 0 : 1);
