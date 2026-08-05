import { Router, type IRouter } from "express";
import { fetchBinanceData } from "../lib/binance";
import { analyseSymbol } from "../lib/overlayAnalysis";
import { generateCommentary, type Commentary } from "../lib/claudeAgent";
import { expensiveRateLimit } from "../lib/rateLimiter";

/**
 * Endpoints for the Android trading-overlay client.
 *
 * The overlay draws on top of an exchange app, but it does NOT read its
 * numbers off the screen — it asks here. Screen capture is only ever used to
 * work out which chart the user is looking at; the prices and indicators come
 * from the exchange through this service, where they are exact.
 */

const router: IRouter = Router();

const SYMBOL_RE = /^[A-Z0-9]{2,20}$/;
const INTERVALS = new Set(["1m", "3m", "5m", "15m", "30m", "1h", "2h", "4h", "6h", "12h", "1d"]);

function parseParams(q: unknown): { symbol: string; interval: string } | null {
  const o = (q ?? {}) as Record<string, unknown>;
  const symbol = String(o.symbol ?? "BTCUSDT").toUpperCase();
  const interval = String(o.interval ?? "15m");
  if (!SYMBOL_RE.test(symbol) || !INTERVALS.has(interval)) return null;
  return { symbol, interval };
}

/** One-shot analysis — indicators, levels, patterns and evidence bullets. */
router.get("/overlay/analysis", expensiveRateLimit, async (req, res): Promise<void> => {
  const p = parseParams(req.query);
  if (!p) {
    res.status(400).json({ error: "Invalid symbol or interval" });
    return;
  }
  try {
    res.json(await analyseSymbol(p.symbol, p.interval));
  } catch (err) {
    req.log.error({ err }, "overlay analysis failed");
    res.status(502).json({ error: "Failed to analyse symbol" });
  }
});

/**
 * AI commentary for the chart the user is looking at.
 *
 * The device sends only the symbol and interval; the analysis is recomputed
 * here from exchange data so a tampered client can't feed the model invented
 * indicator values and get an authoritative-looking signal back.
 */
router.post("/overlay/commentary", expensiveRateLimit, async (req, res): Promise<void> => {
  const p = parseParams(req.body);
  if (!p) {
    res.status(400).json({ error: "Invalid symbol or interval" });
    return;
  }
  const body = (req.body ?? {}) as Record<string, unknown>;
  const prev = (body.previous ?? null) as Commentary | null;
  try {
    const analysis = await analyseSymbol(p.symbol, p.interval);
    const commentary = await generateCommentary(analysis, prev);
    res.json({ ...commentary, analysis });
  } catch (err) {
    req.log.error({ err }, "overlay commentary failed");
    // The overlay must degrade to "technicals only" rather than go blank —
    // it's drawing over a live chart.
    res.status(502).json({ error: "Commentary unavailable" });
  }
});

/**
 * Server-Sent Events price + analysis stream.
 *
 * SSE rather than a WebSocket on purpose: this is one-directional, it survives
 * proxies that mangle upgrades, it reconnects on its own, and on Android it is
 * a plain long-lived HTTP response — far less to get wrong on a flaky mobile
 * connection than a socket you have to keep alive yourself.
 *
 * Two cadences, because they cost very different amounts: price every few
 * seconds, full re-analysis every ~30s. Re-running indicators on every tick
 * would burn the upstream rate limit for numbers that cannot have moved.
 */
router.get("/overlay/stream", async (req, res): Promise<void> => {
  const p = parseParams(req.query);
  if (!p) {
    res.status(400).json({ error: "Invalid symbol or interval" });
    return;
  }
  const { symbol, interval } = p;

  res.set({
    "Content-Type": "text/event-stream",
    "Cache-Control": "no-cache, no-transform",
    Connection: "keep-alive",
    // nginx and several mobile proxies buffer responses by default, which
    // holds every event until the stream ends — i.e. forever. This disables it.
    "X-Accel-Buffering": "no",
  });
  res.flushHeaders?.();

  let closed = false;
  const send = (event: string, data: unknown): void => {
    if (closed) return;
    res.write(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`);
  };

  send("open", { symbol, interval, at: Date.now() });

  const priceTick = async (): Promise<void> => {
    try {
      const d = await fetchBinanceData(symbol);
      // mark price, not last trade — it is what the exchange liquidates
      // against, and the overlay is sitting next to a leveraged position
      send("price", {
        symbol,
        markPrice: d.markPrice,
        fundingRate: d.fundingRate,
        fundingRatePercent: d.fundingRatePercent,
        at: Date.now(),
      });
    } catch (err) {
      // A single upstream hiccup must not kill a stream the phone is relying
      // on — report it as an event and keep the connection open.
      send("error", { scope: "price", message: "upstream unavailable", at: Date.now() });
    }
  };

  const analysisTick = async (): Promise<void> => {
    try {
      send("analysis", await analyseSymbol(symbol, interval));
    } catch (err) {
      send("error", { scope: "analysis", message: "upstream unavailable", at: Date.now() });
    }
  };

  void priceTick();
  void analysisTick();

  const priceTimer = setInterval(() => void priceTick(), 3000);
  const analysisTimer = setInterval(() => void analysisTick(), 30_000);
  // Comment-only heartbeat: keeps intermediaries from reaping an idle
  // connection without emitting an event the client has to handle.
  const heartbeat = setInterval(() => {
    if (!closed) res.write(": ping\n\n");
  }, 15_000);

  const cleanup = (): void => {
    if (closed) return;
    closed = true;
    clearInterval(priceTimer);
    clearInterval(analysisTimer);
    clearInterval(heartbeat);
  };

  req.on("close", cleanup);
  req.on("aborted", cleanup);
  res.on("error", cleanup);
});

export default router;
