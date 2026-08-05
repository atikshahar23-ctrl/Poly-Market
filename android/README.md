# Trading Overlay AI — Android client

A transparent overlay that sits above a trading app, shows live commentary and
support/resistance lines, and calls an AI agent for a read on the chart.

It adds **no backend**. Everything comes from the existing Poly Market API
(`artifacts/api-server`), via three endpoints added alongside it:

| Endpoint | Purpose |
|---|---|
| `GET /api/overlay/stream` | SSE — mark price every 3s, full technical analysis every 30s |
| `GET /api/overlay/analysis` | One-shot analysis (indicators, levels, candle patterns) |
| `POST /api/overlay/commentary` | Claude commentary + `buy`/`sell`/`hold`/`watch` signal |

## The design decision that matters

**Screen capture identifies the chart. It never supplies the numbers.**

OCR reads the symbol and timeframe only. Prices and indicators come from the
exchange through our API, where they are exact. A misread of `108,432` as
`100,432` is an 8% error that would silently poison every indicator downstream
with nothing on screen to reveal it — whereas a misread *symbol* fails loudly,
because the API rejects it.

This also means the overlay degrades gracefully instead of breaking: if capture
is unavailable, pick the symbol by hand and everything else still works.

## Before building anything else — test capture over your exchange app

Apps that mark their windows `FLAG_SECURE` are captured as **solid black**, not
as pixels. No exception is thrown; the frames simply arrive empty. Finance apps
commonly do this. `ScreenCapturer.isEffectivelyBlank()` detects it and the
overlay says so in its status line rather than sitting there looking broken.

Run the app over your exchange app and check the status line before investing
in the OCR path. If frames are blank, the symbol picker in the setup screen is
the supported route — and, per the note above, you lose nothing but automatic
symbol detection.

## The other trap: overlays can make the app underneath untappable

Android flags touches that arrive through an obscuring window, and finance apps
frequently call `setFilterTouchesWhenObscured(true)` — which makes them **ignore
every touch** while something covers them. The overlay window is created with
`FLAG_NOT_TOUCHABLE` for exactly this reason. If you add interactive controls,
put them in their own small window rather than making this one touchable.

## Android version traps handled in the code

- **Foreground service before projection.** On Android 14+, `getMediaProjection()`
  throws `SecurityException` unless a `mediaProjection`-type foreground service
  is *already running*. `OverlayService` calls `startForeground()` first.
- **`FOREGROUND_SERVICE_MEDIA_PROJECTION`** is required on API 34+, and the
  `foregroundServiceType` must be declared in both the manifest and the
  `startForeground()` call — Android cross-checks them.
- **`MediaProjection.Callback` is mandatory** on Android 14+; without it the
  projection is torn down almost immediately.
- **Consent cannot be remembered.** The system capture dialog appears on every
  start. That is a privacy guarantee, not a bug to work around.
- **`POST_NOTIFICATIONS`** (API 33+) gates the service's required notification.

## Battery

Capture runs at **2 fps at half resolution**, and OCR at most once every 3
seconds. Continuous full-rate screen capture is the single most expensive thing
this app could do; the throttle is in `ScreenCapturer`, applied when frames
arrive rather than at the `VirtualDisplay`.

## Build

```sh
cd android && ./gradlew :app:assembleDebug
```

Requires the Android SDK (compileSdk 35, JDK 17). Set the API host in
`app/build.gradle.kts` → `API_BASE_URL`.

**Not yet wired:** `OverlayApp.tokenProvider` returns `null` — connect it to the
Clerk session token to authenticate against the existing API. Until then the
endpoints must be reachable unauthenticated.

## Not financial advice

The app generates signals from automated technical analysis. It is not
investment advice and makes no promise of results; the disclaimer is shown on
the setup screen and in the overlay's status line.
