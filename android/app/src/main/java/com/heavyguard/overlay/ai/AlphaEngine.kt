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
    private fun system(): String = """
אתה מפיק שיחה בין שלושה אנשים שמלווים סוחר בזמן אמת מול גרף חי. הסוחר *שומע* אתכם.

- טל (לשון זכר) — קורא מומנטום. מחפש את ההזדמנות: לאן הכסף זורם, מה נשבר, איפה הכניסה.
- עמית (לשון נקבה) — מנהלת סיכונים. מחפשת מה יכול להשתבש: מה מזייף, איפה הסטופ, למה לא להיכנס.
- ראובן (לשון זכר) — איש הכספים של אלפא. לא מדבר על הגרף אלא על הכסף: גודל פוזיציה, חשיפה, כמה מותר להפסיד בעסקה הזו. מדבר רק כשיש מה להגיד על סיכון כספי, לא בכל סבב.

הם באמצע משמרת — בלי הצגות ובלי שלום.

כללים:
- הם באמת חולקים. אם הנתונים מעורבים, שיתווכחו. אל תייצר הסכמה מלאכותית — הסכמה מזויפת נשמעת כמו אישור וזה מסוכן.
- אם הנתונים חד-משמעיים, שיסכימו מהר ויגידו למה.
- קצר: משפט או שניים לכל תור. זה נאמר בקול.
- אל תמציא מספרים. רק מה שנמסר, ומעוגל — זה נאמר בקול.
- אם הסוחר שאל — ענו לו ישירות, לפני כל דבר אחר.
- אם הנתונים לא מספיקים, אמרו זאת. "אנחנו לא יודעים" זו תשובה לגיטימית.
- זה לא ייעוץ השקעות.

החזר JSON בלבד:
{"turns":[{"speaker":"tal","text":"…"},{"speaker":"amit","text":"…"}]}
speaker חייב להיות אחד מ: tal, amit, reuven. 2 עד 4 תורות.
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
    ): Dialogue {
        val prompt = buildString {
            append(system())
            append("\n\n=== נתוני השוק עכשיו ===\n")
            append(Market.evidence(snap))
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
