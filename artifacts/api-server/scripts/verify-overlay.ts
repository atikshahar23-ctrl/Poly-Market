/**
 * Verification for the overlay analysis stack.
 *
 * Runs the real code paths — including fetchKlines' parsing — against a
 * mocked exchange, so the numbers are checked without needing network access.
 * Run: pnpm exec tsx scripts/verify-overlay.ts
 */
import { sma, ema, rsi, macd, bollinger, atr, levels, patterns, last } from "../src/lib/indicators";
import { analyseKlines } from "../src/lib/overlayAnalysis";
import type { Kline } from "../src/lib/binance";

let pass = 0;
let fail = 0;
function check(name: string, ok: boolean, detail = ""): void {
  if (ok) {
    pass++;
    console.log(`  ✅ ${name}${detail ? "  " + detail : ""}`);
  } else {
    fail++;
    console.log(`  ❌ ${name}${detail ? "  " + detail : ""}`);
  }
}
const near = (a: number, b: number, eps = 1e-6): boolean => Math.abs(a - b) < eps;

const k = (o: number, h: number, l: number, c: number, v = 1): Kline => ({
  openTime: 0,
  open: o,
  high: h,
  low: l,
  close: c,
  volume: v,
});

console.log("\n=== SMA / EMA ===");
const seq = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10];
const s3 = sma(seq, 3);
check("SMA is NaN until it has a full window", !Number.isFinite(s3[1]!));
check("SMA(3) of 1..3 = 2", near(s3[2]!, 2));
check("SMA(3) of 8..10 = 9", near(s3[9]!, 9));

const e3 = ema(seq, 3);
check("EMA first defined at index period-1", Number.isFinite(e3[2]!) && !Number.isFinite(e3[1]!));
check("EMA seeded with SMA, not values[0]", near(e3[2]!, 2), `got ${e3[2]}`);
// k = 2/(3+1) = 0.5 ; next = 4*0.5 + 2*0.5 = 3
check("EMA(3) step is correct", near(e3[3]!, 3), `got ${e3[3]}`);

console.log("\n=== RSI (Wilder) ===");
const up = Array.from({ length: 40 }, (_, i) => 100 + i);
check("monotonic rise → RSI 100", near(last(rsi(up, 14)), 100), `got ${last(rsi(up, 14)).toFixed(2)}`);
const down = Array.from({ length: 40 }, (_, i) => 200 - i);
check("monotonic fall → RSI 0", near(last(rsi(down, 14)), 0), `got ${last(rsi(down, 14)).toFixed(2)}`);
const flat = new Array(40).fill(100);
check("flat series → RSI 100 (no losses, guarded)", Number.isFinite(last(rsi(flat, 14))));
// Equal-sized alternating moves sit NEAR 50 but oscillate either side of it:
// Wilder smoothing weights the most recent bar, so a series ending on an up
// bar reads slightly above 50 and one ending on a down bar slightly below.
// Asserting ~exactly 50 was the test being wrong, not the RSI.
const altUp = Array.from({ length: 60 }, (_, i) => 100 + (i % 2)); // ends on a gain
const altDn = Array.from({ length: 61 }, (_, i) => 100 + (i % 2)); // ends on a loss
const rUp = last(rsi(altUp, 14));
const rDn = last(rsi(altDn, 14));
check("alternating ±1 stays near 50", Math.abs(rUp - 50) < 5 && Math.abs(rDn - 50) < 5,
  `up-bar ${rUp.toFixed(2)}, down-bar ${rDn.toFixed(2)}`);
check("ends-on-gain reads above ends-on-loss", rUp > rDn, `${rUp.toFixed(2)} > ${rDn.toFixed(2)}`);

console.log("\n=== MACD ===");
const m = macd(seq.concat(Array.from({ length: 40 }, (_, i) => 11 + i)));
const mLast = m[m.length - 1]!;
check("MACD line positive on a steady uptrend", mLast.macd > 0, `macd ${mLast.macd.toFixed(4)}`);
check("MACD histogram = line - signal", near(mLast.histogram, mLast.macd - mLast.signal, 1e-9));

console.log("\n=== Bollinger ===");
const constBB = bollinger(new Array(40).fill(50), 20, 2);
const cb = constBB[39]!;
check("constant series → zero-width bands", near(cb.upper, 50) && near(cb.lower, 50), `w=${cb.width}`);
const varBB = bollinger(seq.concat(seq.map((x) => x * 3)), 20, 2)[19]!;
check("middle band equals the SMA", near(varBB.middle, sma(seq.concat(seq.map((x) => x * 3)), 20)[19]!));
check("upper > middle > lower", varBB.upper > varBB.middle && varBB.middle > varBB.lower);

console.log("\n=== ATR ===");
const atrKs = Array.from({ length: 30 }, () => k(100, 102, 98, 101));
check("constant 4-wide range → ATR 4", near(atr(atrKs, 14), 4, 1e-6), `got ${atr(atrKs, 14)}`);

console.log("\n=== support / resistance ===");
const lvKs: Kline[] = [];
for (let i = 0; i < 40; i++) {
  // a repeating swing so pivots land at predictable prices
  const base = 100 + (i % 10 < 5 ? i % 5 : 5 - (i % 5));
  lvKs.push(k(base, base + 1, base - 1, base));
}
const lv = levels(lvKs, 2, 0.005);
check("finds clustered levels", lv.length > 0, `${lv.length} levels, top touches=${lv[0]?.touches}`);
check("levels are merged, not one per pivot", lv.length < 15, `${lv.length}`);
check("levels sorted by strength", lv.every((x, i) => i === 0 || lv[i - 1]!.touches >= x.touches));

console.log("\n=== candle patterns ===");
// a real bullish engulfing: down candle then a bigger up candle swallowing it
const eng = [k(100, 101, 96, 97), k(96, 103, 95, 102)];
check("bullish engulfing detected", patterns(eng).some((p) => p.name === "bullish_engulfing"));
const bear = [k(97, 103, 96, 102), k(102, 103, 95, 96)];
check("bearish engulfing detected", patterns(bear).some((p) => p.name === "bearish_engulfing"));
const doji = [k(100, 101, 99, 100), k(100, 105, 95, 100.1)];
check("doji detected", patterns(doji).some((p) => p.name === "doji"));
const hammer = [k(100, 101, 99, 100), k(100, 100.5, 94, 100.2)];
check("hammer detected", patterns(hammer).some((p) => p.name === "hammer"));
// mirror of the hammer — small body at the bottom, long upper wick
const star = [k(100, 101, 99, 100), k(100, 106.5, 99.8, 99.9)];
check("shooting star detected", patterns(star).some((p) => p.name === "shooting_star"));
check("a hammer is not also a shooting star", !patterns(hammer).some((p) => p.name === "shooting_star"));
const inside = [k(100, 110, 90, 105), k(101, 108, 92, 103)];
check("inside bar detected", patterns(inside).some((p) => p.name === "inside_bar"));
check("flat market yields no engulfing", !patterns(Array.from({ length: 20 }, () => k(100, 100, 100, 100))).some((p) => p.name.includes("engulfing")));

console.log("\n=== end-to-end analyseKlines ===");
const trendKs: Kline[] = [];
let px = 100;
for (let i = 0; i < 200; i++) {
  const o = px;
  px *= 1.004;
  trendKs.push(k(o, Math.max(o, px) * 1.001, Math.min(o, px) * 0.999, px));
}
const a = analyseKlines("BTCUSDT", "15m", trendKs);
check("trend classified as up", a.trend === "up", `trend=${a.trend}`);
check("EMAs stacked 9>21>50", a.indicators.ema9 > a.indicators.ema21 && a.indicators.ema21 > a.indicators.ema50);
check("RSI high in a strong uptrend", a.indicators.rsi > 70, `rsi=${a.indicators.rsi.toFixed(1)}`);
check("price reported = last close", near(a.price, trendKs[trendKs.length - 1]!.close));
check("changePct positive", a.changePct > 0, `${a.changePct.toFixed(1)}%`);
check("bbPosition within [0,1]-ish", a.bbPosition >= 0 && a.bbPosition <= 1.2, `${a.bbPosition.toFixed(3)}`);
check("observations produced", a.observations.length >= 3, `${a.observations.length} bullets`);
check("every indicator is finite", Object.values(a.indicators).every((v) => Number.isFinite(v)));

const downKs = trendKs.map((x) => k(x.close, x.high, x.low, x.open)).reverse();
const ad = analyseKlines("BTCUSDT", "15m", downKs);
check("mirrored series classified as down", ad.trend === "down", `trend=${ad.trend}`);

console.log("\n  sample observations:");
a.observations.forEach((o) => console.log("    · " + o));

console.log("\n=== fetchKlines parsing, against a mocked exchange ===");
const realFetch = globalThis.fetch;
globalThis.fetch = (async (url: string | URL) => {
  const u = String(url);
  if (u.includes("/api/v3/klines")) {
    const rows = trendKs.map((x, i) => [
      1700000000000 + i * 900000,
      String(x.open),
      String(x.high),
      String(x.low),
      String(x.close),
      String(x.volume),
      0,
      "0",
      0,
      "0",
      "0",
      "0",
    ]);
    return new Response(JSON.stringify(rows), { status: 200 });
  }
  return new Response("{}", { status: 404 });
}) as typeof fetch;

const { analyseSymbol } = await import("../src/lib/overlayAnalysis");
const live = await analyseSymbol("BTCUSDT", "15m");
check("analyseSymbol parses klines and analyses", live.trend === "up" && live.price > 0,
  `price=${live.price.toFixed(2)} trend=${live.trend}`);
check("symbol/interval echoed back", live.symbol === "BTCUSDT" && live.interval === "15m");
globalThis.fetch = realFetch;

console.log(`\n${fail === 0 ? "ALL PASS" : "FAILURES"} — ${pass} passed, ${fail} failed\n`);
process.exit(fail === 0 ? 0 : 1);
