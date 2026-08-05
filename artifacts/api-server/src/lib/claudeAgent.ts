/**
 * The AI commentary agent for the trading overlay.
 *
 * Runs SERVER-SIDE, deliberately. The overlay is an Android app, and an API
 * key shipped inside an APK can be pulled out of it in minutes — anyone who
 * downloads the app gets a key billed to us. The phone calls this endpoint
 * with a session token instead; the Anthropic key never leaves the server.
 */

import Anthropic from "@anthropic-ai/sdk";
import type { OverlayAnalysis } from "./overlayAnalysis";

export type Signal = "buy" | "sell" | "hold" | "watch";

export interface Commentary {
  commentary: string;
  signal: Signal;
  confidence: number;
  reasoning: string;
}

/**
 * The response shape is enforced by the API rather than requested in prose.
 * Asking a model to "reply only in JSON" and then parsing what comes back is
 * the failure mode this replaces — a single stray sentence and the parse
 * throws mid-session, on a phone, over a live position.
 */
const COMMENTARY_SCHEMA = {
  type: "object" as const,
  properties: {
    commentary: {
      type: "string" as const,
      description:
        "פרשנות קצרה בעברית על מה שקורה בגרף עכשיו — משפט או שניים, בגובה העיניים, כמו שדרן.",
    },
    signal: {
      type: "string" as const,
      enum: ["buy", "sell", "hold", "watch"],
      description: "The actionable call. 'watch' means a setup is forming but is not triggered.",
    },
    confidence: {
      type: "number" as const,
      description: "0 to 1. Be honest — a low number is more useful than a confident guess.",
    },
    reasoning: {
      type: "string" as const,
      description: "בעברית: על סמך מה נקבע האות, בקצרה.",
    },
  },
  required: ["commentary", "signal", "confidence", "reasoning"],
  additionalProperties: false,
};

const SYSTEM = `אתה שדרן מסחר שמלווה סוחר בזמן אמת מעל גרף חי.

אתה מקבל מדידות טכניות אמיתיות שחושבו מנתוני הבורסה — לא תמונה ולא ניחוש.
התפקיד שלך הוא לקרוא אותן ולהגיד לסוחר מה קורה.

כללים:
- דבר עברית, קצר וברור. משפט או שניים לפרשנות. הסוחר קורא את זה על המסך תוך כדי מסחר.
- אל תמציא מספרים. השתמש רק במה שנמסר לך.
- אם התמונה מעורבת — תגיד "hold" או "watch". רוב הזמן בשוק אין עסקה, וזו תשובה לגיטימית.
- confidence נמוך זה מידע שימושי. אל תנפח אותו.
- אל תחזור על אותה פרשנות שוב ושוב; אם שום דבר מהותי לא השתנה, אמור זאת בקצרה.
- זה לא ייעוץ השקעות ואתה לא מבטיח תוצאות.`;

function client(): Anthropic {
  // Reads ANTHROPIC_API_KEY, ANTHROPIC_AUTH_TOKEN, or an `ant auth login`
  // profile — no key is hardcoded and none is sent to the device.
  return new Anthropic({ baseURL: process.env["ANTHROPIC_BASE_URL"] });
}

/** The evidence handed to the model. Numbers only — no verdicts. */
export function buildPrompt(a: OverlayAnalysis, prev?: Commentary | null): string {
  const i = a.indicators;
  const lv = a.levels
    .slice(0, 4)
    .map((l) => `${l.kind === "support" ? "תמיכה" : "התנגדות"} ${l.price.toFixed(4)} (${l.touches} נגיעות)`)
    .join(", ");
  return [
    `נכס: ${a.symbol}   טווח זמן: ${a.interval}`,
    `מחיר נוכחי: ${a.price}   שינוי בחלון: ${a.changePct.toFixed(2)}%`,
    `מגמה לפי EMA: ${a.trend}`,
    `RSI ${Number.isFinite(i.rsi) ? i.rsi.toFixed(1) : "—"} · MACD ${Number.isFinite(i.macdHistogram) ? i.macdHistogram.toFixed(5) : "—"} · ATR ${Number.isFinite(i.atr) ? i.atr.toFixed(5) : "—"}`,
    `בולינגר: עליון ${i.bbUpper?.toFixed(4)} אמצע ${i.bbMiddle?.toFixed(4)} תחתון ${i.bbLower?.toFixed(4)} · מיקום בתעלה ${(a.bbPosition * 100).toFixed(0)}%`,
    lv ? `רמות: ${lv}` : "רמות: לא זוהו רמות ברורות",
    a.patterns.length ? `תבניות נרות אחרונות: ${a.patterns.map((p) => `${p.name} (${p.bias})`).join(", ")}` : "תבניות נרות: אין",
    "",
    "תצפיות:",
    ...a.observations.map((o) => `- ${o}`),
    prev
      ? `\nהפרשנות הקודמת שלך הייתה: "${prev.commentary}" (אות: ${prev.signal}). אל תחזור עליה מילה במילה — אם שום דבר לא השתנה, אמור זאת בקצרה.`
      : "",
  ]
    .filter(Boolean)
    .join("\n");
}

export async function generateCommentary(
  analysis: OverlayAnalysis,
  prev?: Commentary | null,
): Promise<Commentary> {
  const res = await client().messages.parse({
    model: "claude-opus-5",
    max_tokens: 2048,
    system: SYSTEM,
    // The overlay polls this on a timer over a live position — a slow,
    // maximally-deliberated answer is worth less than a timely one.
    output_config: {
      effort: "low",
      format: { type: "json_schema", name: "commentary", schema: COMMENTARY_SCHEMA },
    },
    messages: [{ role: "user", content: buildPrompt(analysis, prev) }],
  });

  const parsed = res.parsed_output as Commentary | null;
  if (!parsed) throw new Error("model returned no parseable commentary");

  // The schema constrains shape, not range — clamp so a stray value can't
  // drive a confidence bar past its ends on the device.
  return { ...parsed, confidence: Math.max(0, Math.min(1, Number(parsed.confidence) || 0)) };
}
