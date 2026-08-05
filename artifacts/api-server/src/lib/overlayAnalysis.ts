/**
 * Chart analysis for the trading overlay.
 *
 * This is the layer the Android overlay consumes instead of reading numbers
 * off the screen. Screen OCR can tell you WHICH chart the user is looking at;
 * it should never be the source of the numbers themselves — an OCR misread of
 * "108,432" as "100,432" is an 8% error that silently poisons every indicator
 * downstream. The symbol and interval come from the client; the data comes
 * from the exchange.
 */

import { fetchKlines, type Kline } from "./binance";
import {
  ema,
  rsi,
  macd,
  bollinger,
  atr,
  levels,
  patterns,
  last,
  type Level,
  type Pattern,
} from "./indicators";

export interface OverlayAnalysis {
  symbol: string;
  interval: string;
  at: number;
  price: number;
  changePct: number;
  indicators: {
    rsi: number;
    ema9: number;
    ema21: number;
    ema50: number;
    macd: number;
    macdSignal: number;
    macdHistogram: number;
    bbUpper: number;
    bbMiddle: number;
    bbLower: number;
    bbWidth: number;
    atr: number;
  };
  trend: "up" | "down" | "sideways";
  /** how stretched price is inside the Bollinger channel: 0 = lower band, 1 = upper */
  bbPosition: number;
  levels: Level[];
  patterns: Pattern[];
  /** plain-language bullets the AI agent is given as evidence, not as conclusions */
  observations: string[];
}

function trendOf(e9: number, e21: number, e50: number, price: number): "up" | "down" | "sideways" {
  if (!Number.isFinite(e21) || !Number.isFinite(e50)) return "sideways";
  const stacked = e9 > e21 && e21 > e50 && price > e21;
  const inverted = e9 < e21 && e21 < e50 && price < e21;
  if (stacked) return "up";
  if (inverted) return "down";
  return "sideways";
}

export function analyseKlines(symbol: string, interval: string, ks: Kline[]): OverlayAnalysis {
  const closes = ks.map((k) => k.close);
  const price = closes[closes.length - 1] ?? 0;
  const first = closes[0] ?? price;

  const r = last(rsi(closes, 14));
  const e9 = last(ema(closes, 9));
  const e21 = last(ema(closes, 21));
  const e50 = last(ema(closes, 50));
  const m = macd(closes);
  const mLast = [...m].reverse().find((x) => Number.isFinite(x.macd)) ?? {
    macd: NaN,
    signal: NaN,
    histogram: NaN,
  };
  const bb = bollinger(closes, 20, 2);
  const bbLast = [...bb].reverse().find((x) => Number.isFinite(x.middle)) ?? {
    upper: NaN,
    middle: NaN,
    lower: NaN,
    width: NaN,
  };
  const a = atr(ks, 14);

  const bbPosition =
    Number.isFinite(bbLast.upper) && bbLast.upper !== bbLast.lower
      ? (price - bbLast.lower) / (bbLast.upper - bbLast.lower)
      : 0.5;

  const trend = trendOf(e9, e21, e50, price);
  const lv = levels(ks).slice(0, 6);
  const pats = patterns(ks).filter((p) => p.at >= ks.length - 3);

  // Observations are EVIDENCE for the model, phrased without a verdict. If we
  // hand the model conclusions ("this is a buy") it will simply agree with us,
  // and the whole point of the second opinion is lost.
  const obs: string[] = [];
  if (Number.isFinite(r)) {
    if (r >= 70) obs.push(`RSI ${r.toFixed(1)} — overbought territory`);
    else if (r <= 30) obs.push(`RSI ${r.toFixed(1)} — oversold territory`);
    else obs.push(`RSI ${r.toFixed(1)} — neutral`);
  }
  if (trend === "up") obs.push("EMA 9/21/50 stacked bullish, price above the 21");
  else if (trend === "down") obs.push("EMA 9/21/50 stacked bearish, price below the 21");
  else obs.push("EMAs interleaved — no clean trend structure");

  if (Number.isFinite(mLast.histogram)) {
    obs.push(
      `MACD histogram ${mLast.histogram >= 0 ? "positive" : "negative"} (${mLast.histogram.toFixed(4)})`,
    );
  }
  if (bbPosition > 0.95) obs.push("price riding the upper Bollinger band");
  else if (bbPosition < 0.05) obs.push("price pinned to the lower Bollinger band");
  if (Number.isFinite(bbLast.width) && bbLast.width < 0.02)
    obs.push("Bollinger bands unusually tight — compression before expansion");

  const nearest = lv
    .map((l) => ({ ...l, dist: Math.abs(l.price - price) / price }))
    .sort((x, y) => x.dist - y.dist)[0];
  if (nearest && nearest.dist < 0.01) {
    obs.push(
      `price is within ${(nearest.dist * 100).toFixed(2)}% of a ${nearest.kind} at ${nearest.price.toFixed(2)} (${nearest.touches} touches)`,
    );
  }
  for (const p of pats) obs.push(`recent candle pattern: ${p.name} (${p.bias})`);
  if (a > 0) obs.push(`ATR ${a.toFixed(4)} — about ${((a / price) * 100).toFixed(2)}% per candle`);

  return {
    symbol,
    interval,
    at: Date.now(),
    price,
    changePct: first ? ((price - first) / first) * 100 : 0,
    indicators: {
      rsi: r,
      ema9: e9,
      ema21: e21,
      ema50: e50,
      macd: mLast.macd,
      macdSignal: mLast.signal,
      macdHistogram: mLast.histogram,
      bbUpper: bbLast.upper,
      bbMiddle: bbLast.middle,
      bbLower: bbLast.lower,
      bbWidth: bbLast.width,
      atr: a,
    },
    trend,
    bbPosition,
    levels: lv,
    patterns: pats,
    observations: obs,
  };
}

export async function analyseSymbol(symbol: string, interval = "15m"): Promise<OverlayAnalysis> {
  const ks = await fetchKlines(symbol, interval, 200);
  return analyseKlines(symbol, interval, ks);
}
