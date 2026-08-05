/**
 * Technical indicators — the analysis engine behind the trading overlay.
 *
 * These already existed in a private, single-purpose form inside scalp.ts
 * (ema/rsi/atr, not exported). This module is the shared, exported version so
 * the overlay stream, the scalp scanner and anything else compute the SAME
 * numbers instead of drifting apart — two "RSI"s that disagree is a bug that
 * only ever shows up as a signal nobody can reproduce.
 *
 * Every function takes plain arrays and returns plain numbers, so the whole
 * module is trivially testable without touching the network.
 */

import type { Kline } from "./binance";

/** Simple moving average over the last `period` values. */
export function sma(values: number[], period: number): number[] {
  const out: number[] = [];
  let sum = 0;
  for (let i = 0; i < values.length; i++) {
    sum += values[i]!;
    if (i >= period) sum -= values[i - period]!;
    out.push(i >= period - 1 ? sum / period : NaN);
  }
  return out;
}

/**
 * Exponential moving average. Seeded with an SMA of the first `period` values
 * rather than with values[0] — seeding on a single price lets one outlier at
 * the start bias the whole series.
 */
export function ema(values: number[], period: number): number[] {
  const out: number[] = new Array(values.length).fill(NaN);
  if (values.length < period) return out;
  const k = 2 / (period + 1);
  let prev = values.slice(0, period).reduce((a, b) => a + b, 0) / period;
  out[period - 1] = prev;
  for (let i = period; i < values.length; i++) {
    prev = values[i]! * k + prev * (1 - k);
    out[i] = prev;
  }
  return out;
}

/**
 * Wilder's RSI. Uses Wilder smoothing (not a plain average of the last N),
 * which is what every charting package — including Binance's — actually plots.
 * A "simple average" RSI reads several points different on the same candles.
 */
export function rsi(closes: number[], period = 14): number[] {
  const out: number[] = new Array(closes.length).fill(NaN);
  if (closes.length <= period) return out;

  let gain = 0;
  let loss = 0;
  for (let i = 1; i <= period; i++) {
    const d = closes[i]! - closes[i - 1]!;
    if (d >= 0) gain += d;
    else loss -= d;
  }
  gain /= period;
  loss /= period;
  out[period] = loss === 0 ? 100 : 100 - 100 / (1 + gain / loss);

  for (let i = period + 1; i < closes.length; i++) {
    const d = closes[i]! - closes[i - 1]!;
    gain = (gain * (period - 1) + Math.max(0, d)) / period;
    loss = (loss * (period - 1) + Math.max(0, -d)) / period;
    out[i] = loss === 0 ? 100 : 100 - 100 / (1 + gain / loss);
  }
  return out;
}

export interface MacdPoint {
  macd: number;
  signal: number;
  histogram: number;
}

/** MACD(12,26,9) — the line, its signal EMA, and the histogram between them. */
export function macd(closes: number[], fast = 12, slow = 26, signalPeriod = 9): MacdPoint[] {
  const ef = ema(closes, fast);
  const es = ema(closes, slow);
  const line = closes.map((_, i) =>
    Number.isFinite(ef[i]!) && Number.isFinite(es[i]!) ? ef[i]! - es[i]! : NaN,
  );
  // the signal EMA must be seeded only from the defined part of the MACD line
  const firstValid = line.findIndex((v) => Number.isFinite(v));
  const sig: number[] = new Array(closes.length).fill(NaN);
  if (firstValid >= 0) {
    const seeded = ema(line.slice(firstValid), signalPeriod);
    seeded.forEach((v, i) => (sig[firstValid + i] = v));
  }
  return closes.map((_, i) => ({
    macd: line[i]!,
    signal: sig[i]!,
    histogram: Number.isFinite(line[i]!) && Number.isFinite(sig[i]!) ? line[i]! - sig[i]! : NaN,
  }));
}

export interface BollingerBand {
  upper: number;
  middle: number;
  lower: number;
  /** (upper-lower)/middle — how wide the bands are, i.e. how volatile. */
  width: number;
}

/** Bollinger Bands using the POPULATION standard deviation, as TradingView does. */
export function bollinger(closes: number[], period = 20, mult = 2): BollingerBand[] {
  const mid = sma(closes, period);
  return closes.map((_, i) => {
    if (i < period - 1) return { upper: NaN, middle: NaN, lower: NaN, width: NaN };
    const win = closes.slice(i - period + 1, i + 1);
    const m = mid[i]!;
    const variance = win.reduce((a, v) => a + (v - m) ** 2, 0) / period;
    const sd = Math.sqrt(variance);
    return { upper: m + mult * sd, middle: m, lower: m - mult * sd, width: (2 * mult * sd) / m };
  });
}

/** Average True Range — Wilder smoothed. The volatility unit stops are sized in. */
export function atr(klines: Kline[], period = 14): number {
  if (klines.length < period + 1) return 0;
  const trs: number[] = [];
  for (let i = 1; i < klines.length; i++) {
    const k = klines[i]!;
    const prevClose = klines[i - 1]!.close;
    trs.push(Math.max(k.high - k.low, Math.abs(k.high - prevClose), Math.abs(k.low - prevClose)));
  }
  let v = trs.slice(0, period).reduce((a, b) => a + b, 0) / period;
  for (let i = period; i < trs.length; i++) v = (v * (period - 1) + trs[i]!) / period;
  return v;
}

export interface Level {
  price: number;
  /** how many separate swings clustered here — more touches, stronger level */
  touches: number;
  kind: "support" | "resistance";
}

/**
 * Support/resistance from swing pivots.
 *
 * A pivot high is a candle whose high exceeds `lookback` candles either side;
 * a pivot low is the mirror. Nearby pivots are then merged into one level
 * (within `tolerance` of price), because five wicks at "roughly 100k" are one
 * level a trader watches, not five.
 */
export function levels(klines: Kline[], lookback = 3, tolerance = 0.0025): Level[] {
  const pivots: { price: number; kind: "support" | "resistance" }[] = [];
  for (let i = lookback; i < klines.length - lookback; i++) {
    const k = klines[i]!;
    let isHigh = true;
    let isLow = true;
    for (let j = i - lookback; j <= i + lookback; j++) {
      if (j === i) continue;
      if (klines[j]!.high >= k.high) isHigh = false;
      if (klines[j]!.low <= k.low) isLow = false;
    }
    if (isHigh) pivots.push({ price: k.high, kind: "resistance" });
    if (isLow) pivots.push({ price: k.low, kind: "support" });
  }

  const merged: Level[] = [];
  for (const p of pivots) {
    const hit = merged.find(
      (m) => m.kind === p.kind && Math.abs(m.price - p.price) / p.price <= tolerance,
    );
    if (hit) {
      // running mean keeps the level where the wicks actually cluster
      hit.price = (hit.price * hit.touches + p.price) / (hit.touches + 1);
      hit.touches++;
    } else {
      merged.push({ price: p.price, touches: 1, kind: p.kind });
    }
  }
  return merged.sort((a, b) => b.touches - a.touches);
}

export type PatternName =
  | "bullish_engulfing"
  | "bearish_engulfing"
  | "hammer"
  | "shooting_star"
  | "doji"
  | "inside_bar";

export interface Pattern {
  name: PatternName;
  /** index in the kline array where it completed */
  at: number;
  bias: "bullish" | "bearish" | "neutral";
}

/**
 * Candlestick patterns on the last few candles.
 *
 * Deliberately a short list of the ones that are unambiguous to define. A
 * long list of loosely-defined patterns produces a signal on almost every
 * candle, which is worse than no patterns at all.
 */
export function patterns(klines: Kline[]): Pattern[] {
  const out: Pattern[] = [];
  for (let i = 1; i < klines.length; i++) {
    const p = klines[i - 1]!;
    const c = klines[i]!;
    const body = Math.abs(c.close - c.open);
    const range = c.high - c.low;
    if (range <= 0) continue;
    const upper = c.high - Math.max(c.open, c.close);
    const lower = Math.min(c.open, c.close) - c.low;
    const prevBody = Math.abs(p.close - p.open);

    if (body / range < 0.1) out.push({ name: "doji", at: i, bias: "neutral" });

    if (c.close > c.open && p.close < p.open && c.close >= p.open && c.open <= p.close && body > prevBody)
      out.push({ name: "bullish_engulfing", at: i, bias: "bullish" });

    if (c.close < c.open && p.close > p.open && c.open >= p.close && c.close <= p.open && body > prevBody)
      out.push({ name: "bearish_engulfing", at: i, bias: "bearish" });

    // Hammer / shooting star are defined against the candle's RANGE, not its
    // body. Scaling the allowed opposite wick to the body (the first cut here)
    // demands a near-zero wick whenever the body is small — which rejects
    // exactly the long-wick, small-body candles the pattern is meant to catch.
    if (lower >= body * 2 && lower >= range * 0.6 && upper <= range * 0.15)
      out.push({ name: "hammer", at: i, bias: "bullish" });

    if (upper >= body * 2 && upper >= range * 0.6 && lower <= range * 0.15)
      out.push({ name: "shooting_star", at: i, bias: "bearish" });

    if (c.high <= p.high && c.low >= p.low) out.push({ name: "inside_bar", at: i, bias: "neutral" });
  }
  return out;
}

/** Last defined value of a series — indicators are NaN until they have enough history. */
export function last(series: number[]): number {
  for (let i = series.length - 1; i >= 0; i--) if (Number.isFinite(series[i]!)) return series[i]!;
  return NaN;
}
