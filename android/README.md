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
every touch** while something covers them.

**`FLAG_NOT_TOUCHABLE` does not fix this, and believing it did cost a release.**
That flag stops *this* window consuming touches so they fall through — but the
window still *obscures*, so the app below still rejects them. The first build
used a `MATCH_PARENT × MATCH_PARENT` window and made Binance completely
untappable: every touch on screen was an obscured touch.

The only real defence is **area**. The overlay window is sized to the banner it
actually draws (`OverlayView.HEIGHT_DP`) and nothing more, so only that strip is
affected. Position is a user setting for the same reason — the strip has to sit
where that particular app isn't tapped. It defaults to the top, because losing
the symbol picker beats losing the buy/sell buttons.

Two consequences worth keeping in mind:

- **Never grow this window to full screen**, for any feature. Support/resistance
  lines drawn across the chart were the casualty; they are now exact numbers in
  the banner, which is better information anyway since the lines were placed on
  a guessed ±3% band rather than the chart's real axis.
- If you add interactive controls, put them in their own small window rather
  than making this one touchable.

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

## Running it

> Written and reviewed, **never compiled** — there is no Android SDK in the
> environment it was developed in. Expect to fix build-level nits on the first
> `assembleDebug`. Everything below is the intended path, not a replayed one.

### 1. Bring up the API

The app is a client of `artifacts/api-server`; it needs it reachable. Either
deploy it (then skip to step 2 and keep the default `https://heavyguard.com`),
or run it on your machine:

```sh
cd artifacts/api-server
PORT=8791 DATABASE_URL=... CLERK_PUBLISHABLE_KEY=... CLERK_SECRET_KEY=... pnpm dev
curl localhost:8791/api/healthz
```

Then find the LAN address the phone can reach — `localhost` on the phone is the
phone (`ip -4 addr` / `ipconfig getifaddr en0`), e.g. `192.168.1.20`.

### 2. Build and install

```sh
cd android
./gradlew :app:installDebug -PapiBase=http://192.168.1.20:8791
```

Requires the Android SDK (compileSdk 35) and JDK 17. The Gradle wrapper is
committed, so no Gradle install is needed. `-PapiBase` only affects the debug
build; release is pinned to `https://heavyguard.com`.

Cleartext HTTP is permitted **in debug only** (`app/src/debug/res/xml/
network_security_config.xml`). Without that, an `http://` LAN host fails with
"Cleartext HTTP traffic not permitted", which reads like the server is down.

### 3. First launch

Three grants, in this order:

1. **Draw over other apps** — a Settings screen, not a dialog.
2. **Notifications** — the foreground service must show one (API 33+).
3. **Screen capture** — the system dialog, re-shown on *every* start.

Denying capture is fine: the overlay starts in API-only mode and everything
except automatic symbol detection still works.

### 4. Check the status line first

Open your exchange app with the overlay running and read the bottom banner's
status line before anything else. If it says the app blocks capture, that is
`FLAG_SECURE` (see above) — set the symbol by hand in the setup screen and the
OCR path is simply unavailable to you. Knowing this up front saves debugging an
OCR pipeline that is being fed black frames.

**Not yet wired:** `OverlayApp.tokenProvider` returns `null` — connect it to the
Clerk session token to authenticate against the existing API. Until then the
overlay endpoints must be reachable unauthenticated.

## Not financial advice

The app generates signals from automated technical analysis. It is not
investment advice and makes no promise of results; the disclaimer is shown on
the setup screen and in the overlay's status line.
