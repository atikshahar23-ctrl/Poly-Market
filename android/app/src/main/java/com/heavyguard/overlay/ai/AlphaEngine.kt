package com.heavyguard.overlay.ai

import com.heavyguard.overlay.data.Dialogue
import com.heavyguard.overlay.data.Turn
import com.heavyguard.overlay.market.Market
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Alpha's engine, on the phone.
 *
 * This calls Groq or Gemini directly with the user's own key — the same thing
 * arena.html and agents/App.jsx already do in the browser. That is the whole
 * point: the analysts are a copy of what runs in NEXUS, not a new system, and
 * NEXUS has never needed a backend to run them.
 *
 * On the key: it is the USER'S key, typed into their own settings on their own
 * phone, exactly as it is typed into Alpha's settings today. That is a very
 * different thing from shipping *our* key inside an APK that anyone can
 * download and extract — which is what must never happen, and does not here.
 */
object AlphaEngine {

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val JSON = "application/json".toMediaType()

    /**
     * Three voices, because the trader asked for the desk they already have.
     * Tal and Amit are the arena's pair; Reuven is Alpha's finance agent, and
     * he is here for the same reason he is in the agents area — he is the one
     * who talks about the money rather than the chart.
     */
    private fun systemHe(): String = """
אתה מפיק שיחה בין שלושה אנשים שמלווים סוחר בזמן אמת מול גרף חי. הסוחר *שומע* אתכם.

- טל (זכר) — קורא מומנטום. לאן הכסף זורם, מה נשבר, איפה הכניסה.
- עמית (נקבה) — מנהלת סיכונים. מה מזייף, איפה הסטופ, למה לא להיכנס.
- ראובן (זכר) — איש הכספים. גודל פוזיציה, חשיפה, כמה מותר להפסיד. מדבר רק כשיש מה להגיד על כסף.

כללים קשיחים:
- **אסור להמציא פוזיציה.** מצב הסוחר כתוב במפורש בנתונים. אם כתוב שאין לו פוזיציה — הוא לא בעסקה, ואסור לומר "הסטופ שלך", "הרווח שלך" או "צא עכשיו". דברו על כניסה אפשרית בלבד.
- אל תמציאו מספרים. רק מה שנמסר, מעוגל.
- הם באמת חולקים כשהנתונים מעורבים. הסכמה מזויפת נשמעת כמו אישור וזו סכנה.
- קצר: משפט או שניים לתור. זה נאמר בקול.
- כשיש הזדמנות אמיתית — תנו תוכנית מלאה: כניסה, סטופ, יעד, ויחס סיכון-סיכוי. השתמשו בסטופ ה-ATR שנמסר.
- אם אין סטאפ — אמרו זאת בקצרה. רוב הזמן אין עסקה, וזו תשובה מקצועית.
- אם הסוחר שאל — ענו לו ישירות לפני הכל.

החזר JSON בלבד:
{"turns":[{"speaker":"tal","text":"…"}],"signal":"buy|sell|hold|watch","confidence":0.0}
speaker: tal, amit או reuven. 2 עד 4 תורות.
""".trim()

    private fun systemEn(): String = """
You produce a conversation between three people sitting with a trader in front of a live chart. The trader HEARS you.

- Tal — momentum reader. Where money is flowing, what broke, where the entry is.
- Amit — risk manager. What is faking, where the stop goes, why not to take it.
- Reuven — the money guy. Position size, exposure, how much may be lost. Speaks only when there is something to say about money.

Hard rules:
- **Never invent a position.** The trader's state is stated explicitly in the data. If it says he has no position, he is NOT in a trade — never say "your stop", "your profit" or "get out now". Talk about a possible entry only.
- Never invent numbers. Use only what is given, rounded.
- They genuinely disagree when the data is mixed. Fake consensus sounds like corroboration and that is dangerous.
- Short: one or two sentences per turn. This is spoken aloud.
- When there is a real setup, give the full plan: entry, stop, target, and the risk-reward ratio. Use the ATR stop supplied.
- If there is no setup, say so briefly. Most of the time there is no trade, and that is a professional answer.
- If the trader asked something, answer it first.

Return JSON only:
{"turns":[{"speaker":"tal","text":"…"}],"signal":"buy|sell|hold|watch","confidence":0.0}
speaker: tal, amit or reuven. 2 to 4 turns.
""".trim()

    /**
     * @param key the user's Groq or Gemini key
     * @param useGroq which provider the key belongs to
     */
    fun dialogue(
        key: String,
        useGroq: Boolean,
        snap: Market.Snapshot,
        history: List<Turn>,
        userMessage: String?,
        english: Boolean = true,
        inPosition: String? = null,
        /** True on the first exchange after the chart changed. */
        confirmChart: Boolean = false,
    ): Dialogue {
        val prompt = buildString {
            append(if (english) systemEn() else systemHe())
            if (confirmChart) {
                // The trader asked to be told, out loud, which chart they are
                // being given — silence is indistinguishable from watching the
                // wrong asset.
                append(
                    if (english)
                        "\n\nIMPORTANT: this is the first exchange about this chart. Tal's FIRST sentence must confirm exactly what is being watched — the asset and the timeframe — so the trader can hear it is the right one."
                    else
                        "\n\nחשוב: זו השיחה הראשונה על הגרף הזה. המשפט הראשון של טל חייב לאשר בדיוק על מה מסתכלים — הנכס וטווח הזמן — כדי שהסוחר ישמע שזה הגרף הנכון."
                )
            }
            append("\n\n=== MARKET DATA / נתוני השוק ===\n")
            append(Market.evidence(snap, inPosition))
            if (history.isNotEmpty()) {
                append("\n=== מה שכבר נאמר (אל תחזרו) ===\n")
                history.takeLast(6).forEach { append("${who(it.speaker)}: ${it.text}\n") }
            }
            if (!userMessage.isNullOrBlank()) {
                append("\n>>> הסוחר אמר עכשיו: \"$userMessage\"\n>>> ענו לו על זה. זה קודם לכל דבר אחר.")
            }
        }

        val raw = if (useGroq) callGroq(key, prompt) else callGemini(key, prompt)
        return parse(raw) ?: error("לא הצלחתי לפענח את התשובה")
    }

    private fun who(s: String) = when (s) {
        "amit" -> "עמית"; "reuven" -> "ראובן"; "you" -> "הסוחר"; else -> "טל"
    }

    private fun callGroq(key: String, prompt: String): String {
        val body = JSONObject()
            .put("model", "llama-3.3-70b-versatile")
            .put("temperature", 0.6)
            .put("max_tokens", 500)
            .put("response_format", JSONObject().put("type", "json_object"))
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
            .toString().toRequestBody(JSON)

        val req = Request.Builder()
            .url("https://api.groq.com/openai/v1/chat/completions")
            .header("Authorization", "Bearer $key")
            .post(body).build()

        http.newCall(req).execute().use {
            val text = it.body?.string().orEmpty()
            if (!it.isSuccessful) error(providerError(it.code))
            return JSONObject(text).getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").optString("content")
        }
    }

    private fun callGemini(key: String, prompt: String): String {
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts",
                JSONArray().put(JSONObject().put("text", prompt)))))
            .put("generationConfig", JSONObject()
                .put("temperature", 0.6).put("maxOutputTokens", 500)
                .put("responseMimeType", "application/json"))
            .toString().toRequestBody(JSON)

        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent")
            .header("x-goog-api-key", key)
            .post(body).build()

        http.newCall(req).execute().use {
            val text = it.body?.string().orEmpty()
            if (!it.isSuccessful) error(providerError(it.code))
            return JSONObject(text).getJSONArray("candidates").getJSONObject(0)
                .getJSONObject("content").getJSONArray("parts").getJSONObject(0).optString("text")
        }
    }

    /** The two codes a user can actually act on get named; the rest stay generic. */
    private fun providerError(code: Int): String = when (code) {
        401, 403 -> "המפתח לא תקין"
        429 -> "חריגה ממכסת ה-AI — נסה עוד רגע"
        else -> "השירות החזיר שגיאה ($code)"
    }

    /** Tolerant: models fence JSON in code blocks even when told not to. */
    fun parse(raw: String?): Dialogue? {
        if (raw.isNullOrBlank()) return null
        var s = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val a = s.indexOf('{'); val b = s.lastIndexOf('}')
        if (a < 0 || b <= a) return null
        s = s.substring(a, b + 1)

        val o = runCatching { JSONObject(s) }.getOrNull() ?: return null
        val arr = o.optJSONArray("turns") ?: return null
        val turns = buildList {
            for (i in 0 until minOf(arr.length(), 4)) {
                val t = arr.optJSONObject(i) ?: continue
                val text = t.optString("text").trim()
                if (text.isEmpty()) continue
                val sp = t.optString("speaker").lowercase()
                add(Turn(if (sp == "amit" || sp == "reuven") sp else "tal", text))
            }
        }
        if (turns.isEmpty()) return null
        return Dialogue(turns, o.optString("signal", "hold"), o.optDouble("confidence", 0.0))
    }
}
