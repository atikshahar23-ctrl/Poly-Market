package com.heavyguard.overlay.data

import com.heavyguard.overlay.ai.AlphaEngine
import com.heavyguard.overlay.capture.Frame
import com.heavyguard.overlay.market.Market
import com.heavyguard.overlay.vision.ChartOcr
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class Level(val price: Double, val touches: Int, val kind: String)

data class Analysis(
    val symbol: String,
    val interval: String,
    val price: Double,
    val trend: String,
    val rsi: Double,
    val bbPosition: Double,
    val levels: List<Level>,
    val observations: List<String>,
)

data class Commentary(
    val commentary: String,
    val signal: String,   // buy | sell | hold | watch
    val confidence: Double,
    val reasoning: String,
)

/** One analyst's line. `speaker` is "tal" or "amit" — the device maps it to a voice. */
data class Turn(val speaker: String, val text: String)

data class Dialogue(
    val turns: List<Turn>,
    val signal: String,
    val confidence: Double,
)

data class OverlayState(
    val symbol: String = "BTCUSDT",
    val interval: String = "15m",
    val markPrice: Double? = null,
    val fundingRatePercent: Double? = null,
    val analysis: Analysis? = null,
    val commentary: Commentary? = null,
    val captureAvailable: Boolean = true,
    val connected: Boolean = false,
    val error: String? = null,
)

/**
 * Single source of truth for the overlay.
 *
 * The split is the whole point of the design: the SYMBOL comes from the
 * screen (or the user's picker), and every NUMBER comes from the API. Screen
 * pixels never become prices.
 */
object OverlayRepository {

    private val _state = MutableStateFlow(OverlayState())
    fun stream(): StateFlow<OverlayState> = _state.asStateFlow()

    private var api: ApiClient? = null
    private var lastOcrAt = 0L
    private var manualSymbol: String? = null
    private var lastSpokenChart: String? = null

    fun attach(client: ApiClient) {
        // Kept only so the app object still compiles; nothing routes through it.
        api = client
    }

    /**
     * @param manual true only when the trader has explicitly chosen to pin the
     *   asset. It must NOT be set merely because the setup field had a default
     *   in it — doing that pinned every install to BTCUSDT and disabled screen
     *   detection permanently, so the analysts discussed Bitcoin no matter what
     *   chart was actually open. The typed value is still used as the starting
     *   point and as the fallback when capture is unavailable.
     */
    fun setSymbol(symbol: String, interval: String, manual: Boolean = false) {
        manualSymbol = if (manual) symbol else null
        lastSpokenChart = null          // force a fresh out-loud confirmation
        _state.value = _state.value.copy(symbol = symbol, interval = interval)
    }

    suspend fun onFrame(frame: Frame) {
        val bmp = frame.bitmap ?: return
        // OCR is the expensive part of the pipeline; the user does not change
        // symbol twice a second. Once every 3s is responsive and nearly free.
        val now = System.currentTimeMillis()
        if (now - lastOcrAt < 3_000) return
        lastOcrAt = now
        if (manualSymbol != null) return

        val ctx = ChartOcr.read(bmp)
        val sym = ctx.symbol ?: return
        // Binance shows perps as "BTCUSDT Perp" and spot as "BTC/USDT"; the
        // klines endpoint wants the bare pair.
        val clean = sym.uppercase().replace("/", "").replace("-", "").trim()
        if (clean.length < 5) return
        val iv = ctx.interval ?: _state.value.interval
        if (clean == _state.value.symbol && iv == _state.value.interval) return
        _state.value = _state.value.copy(symbol = clean, interval = iv)
    }

    private fun reconnect() {
        val c = api ?: return
        val s = _state.value
        c.connect(s.symbol, s.interval, object : ApiClient.Listener {
            override fun onOpen() {
                _state.value = _state.value.copy(connected = true, error = null)
            }

            override fun onPrice(mark: Double, fundingPct: Double?) {
                _state.value = _state.value.copy(markPrice = mark, fundingRatePercent = fundingPct)
            }

            override fun onAnalysis(a: Analysis) {
                _state.value = _state.value.copy(analysis = a)
            }

            override fun onCommentary(c2: Commentary) {
                _state.value = _state.value.copy(commentary = c2)
            }

            override fun onError(message: String) {
                // Report, don't blank the overlay — it is drawn over a live
                // chart and an empty panel is worse than a stale one.
                _state.value = _state.value.copy(connected = false, error = message)
            }
        })
    }

    /**
     * The accessibility service reported the chart on screen. This is the only
     * detection path that survives an exchange app's FLAG_SECURE, so it
     * outranks anything the (now vestigial) capture path would say.
     */
    fun onDetected(symbol: String, interval: String?) {
        if (manualSymbol != null) return          // an explicit pin still wins
        val s = _state.value
        val iv = interval ?: s.interval
        if (symbol == s.symbol && iv == s.interval) return
        lastSpokenChart = null                    // make them confirm it out loud
        _state.value = s.copy(symbol = symbol, interval = iv)
    }

    fun setDetectionAvailable(on: Boolean) {
        _state.value = _state.value.copy(captureAvailable = on)
    }

    fun setCaptureAvailable(available: Boolean) {
        _state.value = _state.value.copy(captureAvailable = available)
    }

    /**
     * Ask the analysts for their next exchange about whatever chart is current.
     *
     * The symbol is resolved here rather than passed in, so the caller cannot
     * request commentary about one asset while the trader is looking at
     * another — the whole promise of the app is that it is talking about the
     * chart on screen.
     */
    /**
     * Candles from Binance, indicators computed here, then Alpha's engine.
     * No backend is involved at any step — this is the browser pipeline from
     * the arena, moved onto the phone.
     */
    fun requestDialogue(
        key: String,
        useGroq: Boolean,
        english: Boolean,
        inPosition: String?,
        userMessage: String?,
        history: List<Turn>,
        onResult: (Dialogue) -> Unit,
        onError: (String) -> Unit,
    ) {
        if (key.isBlank()) { onError("חסר מפתח AI — הוסף אותו בהגדרות"); return }
        val s = _state.value
        Thread {
            val result = runCatching {
                val candles = Market.fetch(s.symbol, s.interval)
                val snap = Market.analyse(s.symbol, s.interval, candles)
                // Confirm the chart out loud whenever it changed since the
                // last exchange — the trader must be able to HEAR that the
                // analysts are on the right asset.
                val chartId = s.symbol + "/" + s.interval
                val confirm = lastSpokenChart != chartId
                lastSpokenChart = chartId
                snap to AlphaEngine.dialogue(
                    key, useGroq, snap, history, userMessage,
                    english = english, inPosition = inPosition.takeIf { !it.isNullOrBlank() },
                    confirmChart = confirm,
                )
            }
            result.fold(
                onSuccess = { (snap, d) ->
                    _state.value = _state.value.copy(
                        connected = true, error = null, markPrice = snap.price,
                    )
                    onResult(d)
                },
                onFailure = { e ->
                    val msg = e.message ?: "לא הצלחתי לנתח"
                    _state.value = _state.value.copy(connected = false, error = msg)
                    onError(msg)
                },
            )
        }.start()
    }
}
