package com.heavyguard.overlay.data

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Client for the existing Poly Market API (heavyguard.com) — this app adds no
 * backend of its own.
 *
 * The Claude call lives on the server, not here: an API key inside an APK can
 * be extracted by anyone who downloads it. The phone sends a session token and
 * gets back the finished commentary.
 */
class ApiClient(
    /** Read per request, not captured once — the user can change it at runtime. */
    private val baseUrl: () -> String,
    /** Clerk session token, refreshed by the app; may be null while signed out. */
    private val tokenProvider: () -> String?,
) {

    interface Listener {
        fun onOpen()
        fun onPrice(mark: Double, fundingPct: Double?)
        fun onAnalysis(a: Analysis)
        fun onCommentary(c: Commentary)
        fun onError(message: String)
    }

    private val http = OkHttpClient.Builder()
        // The SSE stream is long-lived by design — a read timeout would kill
        // it every time the market is quiet. The server's 15s heartbeat is
        // what proves the connection is alive.
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private var source: EventSource? = null
    private var commentaryAt = 0L

    fun connect(symbol: String, interval: String, listener: Listener) {
        source?.cancel()
        val req = Request.Builder()
            .url("${baseUrl()}/api/overlay/stream?symbol=$symbol&interval=$interval")
            .header("Accept", "text/event-stream")
            .apply { tokenProvider()?.let { header("Authorization", "Bearer $it") } }
            .build()

        source = EventSources.createFactory(http).newEventSource(req, object : EventSourceListener() {
            override fun onOpen(eventSource: EventSource, response: okhttp3.Response) = listener.onOpen()

            override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                runCatching {
                    val o = JSONObject(data)
                    when (type) {
                        "price" -> listener.onPrice(
                            o.optDouble("markPrice"),
                            o.optDouble("fundingRatePercent").takeIf { !it.isNaN() },
                        )
                        "analysis" -> {
                            val a = parseAnalysis(o)
                            listener.onAnalysis(a)
                            maybeRequestCommentary(a, listener)
                        }
                        // The server keeps the stream open through upstream
                        // failures and reports them as events — surface it
                        // rather than treating it as a disconnect.
                        "error" -> listener.onError(o.optString("message", "upstream unavailable"))
                    }
                }
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: okhttp3.Response?) {
                listener.onError(t?.message ?: "connection lost")
            }
        })
    }

    private fun parseAnalysis(o: JSONObject): Analysis {
        val ind = o.optJSONObject("indicators") ?: JSONObject()
        val levels = buildList {
            val arr = o.optJSONArray("levels") ?: return@buildList
            for (i in 0 until arr.length()) {
                val l = arr.getJSONObject(i)
                add(Level(l.optDouble("price"), l.optInt("touches"), l.optString("kind")))
            }
        }
        val obs = buildList {
            val arr = o.optJSONArray("observations") ?: return@buildList
            for (i in 0 until arr.length()) add(arr.getString(i))
        }
        return Analysis(
            symbol = o.optString("symbol"),
            interval = o.optString("interval"),
            price = o.optDouble("price"),
            trend = o.optString("trend"),
            rsi = ind.optDouble("rsi"),
            bbPosition = o.optDouble("bbPosition"),
            levels = levels,
            observations = obs,
        )
    }

    /**
     * Commentary is the expensive call, so it is rate-limited on the client
     * too — the server re-analyses every 30s and there is no value in asking
     * the model to re-narrate an unchanged chart more often than that.
     */
    private fun maybeRequestCommentary(a: Analysis, listener: Listener) {
        val now = System.currentTimeMillis()
        if (now - commentaryAt < 30_000) return
        commentaryAt = now

        val body = JSONObject()
            .put("symbol", a.symbol)
            .put("interval", a.interval)
            .toString()
            .toRequestBody("application/json".toMediaType())

        val req = Request.Builder()
            .url("${baseUrl()}/api/overlay/commentary")
            .post(body)
            .apply { tokenProvider()?.let { header("Authorization", "Bearer $it") } }
            .build()

        http.newCall(req).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                // Technicals keep rendering without the narration.
                listener.onError("commentary unavailable")
            }

            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                response.use {
                    val text = it.body?.string() ?: return
                    if (!it.isSuccessful) { listener.onError("commentary unavailable"); return }
                    runCatching {
                        val o = JSONObject(text)
                        listener.onCommentary(
                            Commentary(
                                commentary = o.optString("commentary"),
                                signal = o.optString("signal", "hold"),
                                confidence = o.optDouble("confidence", 0.0),
                                reasoning = o.optString("reasoning"),
                            )
                        )
                    }
                }
            }
        })
    }

    /**
     * Ask the two analysts for their next exchange, optionally answering
     * something the trader just said.
     *
     * `history` is sent so they do not restate the same point every cycle. The
     * server trims it as well — this is a convenience, not a trust boundary.
     */
    fun dialogue(
        symbol: String,
        interval: String,
        userMessage: String?,
        history: List<Turn>,
        onResult: (Dialogue) -> Unit,
        onError: (String) -> Unit,
    ) {
        val hist = JSONArray()
        history.takeLast(6).forEach {
            hist.put(JSONObject().put("speaker", it.speaker).put("text", it.text))
        }
        val body = JSONObject()
            .put("symbol", symbol)
            .put("interval", interval)
            .put("history", hist)
            .apply { userMessage?.let { put("userMessage", it) } }
            .toString()
            .toRequestBody("application/json".toMediaType())

        val req = Request.Builder()
            .url("${baseUrl()}/api/overlay/dialogue")
            .post(body)
            .apply { tokenProvider()?.let { header("Authorization", "Bearer $it") } }
            .build()

        http.newCall(req).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                onError(e.message ?: "אין חיבור לשרת")
            }

            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                response.use {
                    val text = it.body?.string()
                    if (!it.isSuccessful || text == null) {
                        // Name the one failure that is almost certainly a
                        // deployment mistake rather than a transient fault: a
                        // 404 means the server is running code that predates
                        // these endpoints, and "server unavailable" would send
                        // the reader hunting in entirely the wrong place.
                        onError(
                            if (it.code == 404) "השרת לא מכיר את /api/overlay — הקוד לא פרוס"
                            else "השרת לא זמין (${it.code})",
                        )
                        return
                    }
                    var failed: String? = null
                    runCatching {
                        val o = JSONObject(text)
                        val arr = o.optJSONArray("turns")
                        val turns = buildList {
                            for (i in 0 until (arr?.length() ?: 0)) {
                                val t = arr!!.getJSONObject(i)
                                val line = t.optString("text").trim()
                                if (line.isNotEmpty()) add(Turn(t.optString("speaker", "tal"), line))
                            }
                        }
                        if (turns.isEmpty()) {
                            failed = "לא התקבלה תשובה"
                        } else {
                            onResult(
                                Dialogue(
                                    turns = turns,
                                    signal = o.optString("signal", "hold"),
                                    confidence = o.optDouble("confidence", 0.0),
                                )
                            )
                        }
                    }.onFailure { failed = "תשובה לא תקינה מהשרת" }
                    failed?.let(onError)
                }
            }
        })
    }

    fun close() {
        source?.cancel()
        source = null
    }
}
