package com.heavyguard.overlay.vision

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.heavyguard.overlay.data.OverlayRepository

/**
 * Reads which chart is on screen from the VIEW TREE, not from pixels.
 *
 * This replaces the MediaProjection + OCR path, which could never have worked
 * over an exchange app. FLAG_SECURE — which finance apps set — makes captured
 * frames arrive solid black, so the OCR ran on nothing and the symbol never
 * changed from its default. FLAG_SECURE protects the *pixels*; an accessibility
 * service reads the *text nodes*, and is unaffected. That is why screen-reader
 * apps work over banking apps, and it is the API Android provides for exactly
 * this purpose rather than a way around the protection.
 *
 * It is also strictly better where both would work: no OCR misreads, no
 * screen-capture consent dialog on every start, and no continuous bitmap
 * pipeline burning battery.
 *
 * Only the symbol and interval are read. Prices still come from the exchange,
 * where they are exact — a misread price would silently poison every indicator,
 * while a misread symbol fails loudly because the klines endpoint rejects it.
 */
class ChartAccessibilityService : AccessibilityService() {

    companion object {
        /**
         * A trading pair as the exchange renders it: "BTCUSDT", "BTC/USDT",
         * "ETHUSDT Perp". The quote asset is anchored to a known list so that
         * ordinary interface words cannot masquerade as a pair.
         */
        private val PAIR = Regex(
            """\b([A-Z]{2,10})\s*[/\-]?\s*(USDT|USDC|FDUSD|BUSD|TUSD|BTC|ETH|BNB)\b"""
        )

        /** Anchored: "15m" must be a token, not the tail of "3315m". */
        private val INTERVAL = Regex("""(?<![A-Za-z0-9])(\d+)\s*(m|h|d|w|M)(?![A-Za-z0-9])""")

        private val VALID_INTERVALS = setOf(
            "1m", "3m", "5m", "15m", "30m", "1h", "2h", "4h", "6h", "8h", "12h", "1d", "3d", "1w",
        )

        /** Re-reading the tree on every event would be constant work for nothing. */
        private const val MIN_GAP_MS = 1500L
    }

    private var lastScanAt = 0L
    private var lastSymbol: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        OverlayRepository.setDetectionAvailable(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val now = System.currentTimeMillis()
        if (now - lastScanAt < MIN_GAP_MS) return
        lastScanAt = now

        // rootInActiveWindow is null while the screen is off or during
        // transitions — a normal state, not an error.
        val root = rootInActiveWindow ?: return
        val texts = ArrayList<String>(64)
        try {
            collect(root, texts, 0)
        } finally {
            // Nodes are a limited system resource; leaking them degrades the
            // whole device's accessibility stack, not just this app.
            runCatching { root.recycle() }
        }
        if (texts.isEmpty()) return

        val symbol = findSymbol(texts) ?: return
        val interval = findInterval(texts)

        // Only report real changes — the repository restarts the analysis and
        // makes the analysts confirm the chart out loud each time.
        if (symbol == lastSymbol && interval == null) return
        lastSymbol = symbol
        OverlayRepository.onDetected(symbol, interval)
    }

    /** Depth-bounded: a deep tree is not worth unbounded recursion on a phone. */
    private fun collect(node: AccessibilityNodeInfo?, out: MutableList<String>, depth: Int) {
        if (node == null || depth > 12 || out.size > 400) return
        node.text?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
        node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collect(child, out, depth + 1)
            runCatching { child.recycle() }
        }
    }

    /**
     * The pair the exchange is showing. Earlier nodes win: trading apps put the
     * active pair in the title bar, and later matches are usually the watchlist
     * or an order-book row for something else entirely.
     */
    private fun findSymbol(texts: List<String>): String? {
        for (t in texts) {
            val m = PAIR.find(t.uppercase()) ?: continue
            val base = m.groupValues[1]
            val quote = m.groupValues[2]
            if (base == quote) continue                 // "USDTUSDT" is a misread
            val pair = base + quote
            if (pair.length < 5) continue
            return pair
        }
        return null
    }

    private fun findInterval(texts: List<String>): String? {
        for (t in texts) {
            val m = INTERVAL.find(t) ?: continue
            // Binance writes months as an uppercase M and minutes lowercase.
            val iv = m.groupValues[1] + m.groupValues[2]
            if (iv in VALID_INTERVALS) return iv
        }
        return null
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        OverlayRepository.setDetectionAvailable(false)
        super.onDestroy()
    }
}
