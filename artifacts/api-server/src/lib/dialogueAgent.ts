/**
 * Two analysts talking to each other about the chart, out loud.
 *
 * This is a different product from `claudeAgent.ts`, not a variation on it.
 * That one writes a caption to be READ off a banner: terse, one sentence, sized
 * to a strip of screen. This one writes speech to be HEARD while the trader
 * looks at the chart and does something else entirely, so the constraints
 * invert — no screen budget, but a hard attention budget, and every number has
 * to survive being spoken rather than scanned.
 *
 * The two-voice format is the point. A single narrator asserting a call gives
 * the listener nothing to weigh; two analysts who genuinely disagree expose the
 * argument, and disagreement is the most honest thing an automated system can
 * report about a market that has not made up its mind. When they converge, that
 * agreement means something, because it was not built in.
 *
 * Runs SERVER-SIDE for the same reason as the commentary agent: an API key
 * inside an APK is extractable by anyone who downloads it.
 */

import Anthropic from "@anthropic-ai/sdk";
import type { OverlayAnalysis } from "./overlayAnalysis";
import { buildPrompt } from "./claudeAgent";
import type { Signal } from "./claudeAgent";

/** Stable ids — the device maps these to two distinct TTS voices. */
export const SPEAKERS = ["tal", "amit"] as const;
export type Speaker = (typeof SPEAKERS)[number];

export interface Turn {
  speaker: Speaker;
  text: string;
}

export interface Dialogue {
  turns: Turn[];
  signal: Signal;
  confidence: number;
}

export interface DialogueRequest {
  /** What the trader just said, if anything. Answering this outranks the chatter. */
  userMessage?: string | null;
  /** Recent turns, so they do not reintroduce themselves every 30 seconds. */
  history?: Turn[];
}

const DIALOGUE_SCHEMA = {
  type: "object" as const,
  properties: {
    turns: {
      type: "array" as const,
      description:
        "חילופי הדברים. 2-4 תורות. כל תור משפט או שניים לכל היותר — זה נאמר בקול, לא נקרא.",
      items: {
        type: "object" as const,
        properties: {
          speaker: { type: "string" as const, enum: ["tal", "amit"] },
          text: {
            type: "string" as const,
            description:
              "עברית מדוברת. מספרים ייאמרו בקול — עגל אותם (108,400 ולא 108,412.7).",
          },
        },
        required: ["speaker", "text"],
        additionalProperties: false,
      },
    },
    signal: {
      type: "string" as const,
      enum: ["buy", "sell", "hold", "watch"],
      description:
        "The call the two of them land on together. If they genuinely disagree, that is 'hold' or 'watch' — do not manufacture a verdict.",
    },
    confidence: {
      type: "number" as const,
      description:
        "0 to 1. Lower it when they disagree. An honest low number is the whole value of running two of them.",
    },
  },
  required: ["turns", "signal", "confidence"],
  additionalProperties: false,
};

const SYSTEM = `אתה מפיק שיחה בין שני אנליסטים שמלווים סוחר בזמן אמת מעל גרף חי.
הסוחר *שומע* אתכם. הוא לא מסתכל על טקסט — הוא מסתכל על הגרף.

הדמויות:
- **טל** (לשון זכר) — קורא מומנטום. מחפש את ההזדמנות: לאן הכסף זורם, מה נשבר, איפה הכניסה.
- **עמית** (לשון נקבה) — מנהלת סיכונים. מחפשת את מה שיכול להשתבש: מה מזייף, איפה הסטופ, למה לא להיכנס.

הם לא מציגים את עצמם ולא אומרים שלום. הם באמצע משמרת.

כללים:
- **הם באמת חולקים.** אם הנתונים מעורבים, שיתווכחו. אל תייצר הסכמה מלאכותית — הסכמה מזויפת בין שני קולות היא גרועה יותר מקול אחד, כי היא נשמעת כמו אישור.
- אם הנתונים כן חד-משמעיים, שיסכימו מהר ויגידו למה. אל תמתח ויכוח שאין.
- **קצר.** כל תור משפט או שניים. זה נאמר בקול תוך כדי מסחר.
- **אל תמציא מספרים.** רק מה שנמסר. עגל מספרים — הם נאמרים בקול.
- אל תחזור על מה שכבר נאמר בהיסטוריה. אם שום דבר לא השתנה, שאחד מהם יגיד את זה במשפט ודי.
- אם הסוחר שאל שאלה — ענו לה ישירות, כשאלה קודמת לפטפוט. מותר לחלוק גם בתשובה.
- אם הנתונים לא תומכים בתשובה, אמרו את זה. "אנחנו לא יודעים" זו תשובה לגיטימית.
- זה לא ייעוץ השקעות ואין הבטחה לתוצאות.`;

function client(): Anthropic {
  return new Anthropic({ baseURL: process.env["ANTHROPIC_BASE_URL"] });
}

function buildDialoguePrompt(a: OverlayAnalysis, req: DialogueRequest): string {
  const parts = [buildPrompt(a, null)];

  if (req.history?.length) {
    parts.push(
      "",
      "מה שכבר נאמר (אל תחזרו על זה):",
      ...req.history.slice(-6).map((t) => `${t.speaker === "tal" ? "טל" : "עמית"}: ${t.text}`),
    );
  }

  // Last, and explicitly flagged: a question from the trader is the reason this
  // call is happening at all, and it must not read as one more data field.
  if (req.userMessage?.trim()) {
    parts.push(
      "",
      `>>> הסוחר אמר עכשיו: "${req.userMessage.trim()}"`,
      ">>> ענו לו על זה. זה קודם לכל דבר אחר.",
    );
  }

  return parts.join("\n");
}

export async function generateDialogue(
  analysis: OverlayAnalysis,
  req: DialogueRequest = {},
): Promise<Dialogue> {
  const res = await client().messages.parse({
    model: "claude-opus-5",
    max_tokens: 2048,
    system: SYSTEM,
    // Spoken over a live position: a timely answer beats a maximally
    // deliberated one. The trader is waiting with the chart in front of them.
    output_config: {
      effort: "low",
      format: { type: "json_schema", name: "dialogue", schema: DIALOGUE_SCHEMA },
    },
    messages: [{ role: "user", content: buildDialoguePrompt(analysis, req) }],
  });

  const parsed = res.parsed_output as Dialogue | null;
  if (!parsed) throw new Error("model returned no parseable dialogue");

  // The schema constrains shape, not range or length. Both matter here: this
  // goes to a speech synthesiser, where an overlong reply is not a layout bug
  // but forty seconds the trader cannot interrupt.
  const turns = (Array.isArray(parsed.turns) ? parsed.turns : [])
    .filter((t): t is Turn => !!t && typeof t.text === "string" && t.text.trim().length > 0)
    .slice(0, 4)
    .map((t) => ({
      speaker: (SPEAKERS as readonly string[]).includes(t.speaker) ? t.speaker : "tal",
      text: t.text.trim(),
    }));

  if (!turns.length) throw new Error("model returned an empty dialogue");

  return {
    turns,
    signal: parsed.signal,
    confidence: Math.max(0, Math.min(1, Number(parsed.confidence) || 0)),
  };
}
