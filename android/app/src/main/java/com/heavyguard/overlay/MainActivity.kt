package com.heavyguard.overlay

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.heavyguard.overlay.data.OverlayRepository
import com.heavyguard.overlay.data.Prefs
import com.heavyguard.overlay.service.OverlayService

/**
 * Setup screen — used once, then never again. The app has no UI while running;
 * the analysts are audio and the notification is the only control surface.
 *
 * Two permissions matter here, and neither is a plain dialog:
 *  - MediaProjection consent is a system dialog that MUST be re-shown on every
 *    start. There is no "remember this" — that is an Android privacy
 *    guarantee, not something to engineer around.
 *  - POST_NOTIFICATIONS (API 33+) gates the foreground-service notification,
 *    which is where the "talk" button lives — so denying it costs the trader
 *    the ability to ask questions, not just a status line.
 *
 * SYSTEM_ALERT_WINDOW is deliberately gone. Nothing is drawn over other apps.
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme(colorScheme = darkColorScheme()) { SetupScreen() } }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SetupScreen() {
    val context = LocalContext.current
    var running by remember { mutableStateOf(false) }
    var symbol by remember { mutableStateOf("BTCUSDT") }
    var interval by remember { mutableStateOf("15m") }
    var canNotify by remember { mutableStateOf(hasPermission(context, NOTIFICATIONS)) }
    var canRecord by remember { mutableStateOf(hasPermission(context, Manifest.permission.RECORD_AUDIO)) }
    var llmKey by remember { mutableStateOf(Prefs.llmKey(context)) }
    var useGroq by remember { mutableStateOf(Prefs.useGroq(context)) }
    var probe by remember { mutableStateOf("") }
    var english by remember { mutableStateOf(Prefs.english(context)) }
    var rate by remember { mutableStateOf(Prefs.rate(context)) }
    var position by remember { mutableStateOf(Prefs.position(context)) }
    var pinSymbol by remember { mutableStateOf(false) }
    // Re-read on every recomposition: the grant happens in Android's settings,
    // so the only signal we get is the user coming back to this screen.
    val a11yOn = isAccessibilityOn(context)

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> canNotify = granted }

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> canRecord = granted }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        // A denied consent is a normal outcome, not an error — start anyway.
        // Capture only ever supplied the symbol, and that is set above.
        val intent = Intent(context, OverlayService::class.java).apply {
            action = OverlayService.ACTION_START
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                putExtra(OverlayService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(OverlayService.EXTRA_RESULT_DATA, result.data)
            }
        }
        context.startForegroundService(intent)
        running = true
    }

    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.app_name)) }) }) { pad ->
        Column(
            Modifier.padding(pad).padding(20.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(stringResource(R.string.setup_intro), style = MaterialTheme.typography.bodyMedium)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                PermissionRow(
                    label = stringResource(R.string.perm_notifications),
                    granted = canNotify,
                    onGrant = { notifLauncher.launch(NOTIFICATIONS) },
                )
            }
            // The one that decides whether they see your chart at all. It is
            // granted from Android's own settings screen, like the overlay
            // permission used to be — there is no in-app dialog for it.
            PermissionRow(
                label = stringResource(R.string.perm_accessibility),
                granted = a11yOn,
                onGrant = {
                    context.startActivity(
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                },
            )
            Text(stringResource(R.string.a11y_hint), style = MaterialTheme.typography.bodySmall)

            PermissionRow(
                label = stringResource(R.string.perm_microphone),
                granted = canRecord,
                onGrant = { micLauncher.launch(Manifest.permission.RECORD_AUDIO) },
            )

            HorizontalDivider()

            // Alpha's own AI key — the same one the arena and the agents area
            // already use. It stays on this device and is sent only to the
            // provider it belongs to. No server of ours is involved anywhere.
            OutlinedTextField(
                value = llmKey,
                onValueChange = { llmKey = it; Prefs.setLlmKey(context, it); probe = "" },
                label = { Text(stringResource(R.string.llm_key)) },
                supportingText = { Text(stringResource(R.string.llm_key_hint)) },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf(true to "Groq", false to "Gemini").forEachIndexed { i, (isGroq, label) ->
                    SegmentedButton(
                        selected = useGroq == isGroq,
                        onClick = { useGroq = isGroq; Prefs.setProvider(context, isGroq); probe = "" },
                        shape = SegmentedButtonDefaults.itemShape(i, 2),
                    ) { Text(label) }
                }
            }
            OutlinedButton(
                onClick = {
                    probe = "…"
                    // Run the real pipeline once — candles, indicators, engine —
                    // so a failure names the step that actually broke instead of
                    // making the user install and guess.
                    Thread {
                        val msg = runCatching {
                            val cs = com.heavyguard.overlay.market.Market.fetch(symbol, interval)
                            val snap = com.heavyguard.overlay.market.Market.analyse(symbol, interval, cs)
                            val d = com.heavyguard.overlay.ai.AlphaEngine.dialogue(
                                llmKey.trim(), useGroq, snap, emptyList(), null,
                                english = english, inPosition = position.ifBlank { null },
                                confirmChart = true,
                            )
                            "✓ עובד — ${d.turns.first().text}"
                        }.getOrElse { "✗ ${it.message}" }
                        Handler(Looper.getMainLooper()).post { probe = msg }
                    }.start()
                },
                enabled = llmKey.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.test_connection)) }
            if (probe.isNotEmpty()) Text(probe, style = MaterialTheme.typography.bodySmall)

            HorizontalDivider()

            // Language and speed, the two things worth changing mid-session.
            Text(stringResource(R.string.speech), style = MaterialTheme.typography.labelLarge)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf(true to "English", false to "עברית").forEachIndexed { i, (isEn, label) ->
                    SegmentedButton(
                        selected = english == isEn,
                        onClick = { english = isEn; Prefs.setEnglish(context, isEn) },
                        shape = SegmentedButtonDefaults.itemShape(i, 2),
                    ) { Text(label) }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(stringResource(R.string.speed) + "  " + String.format("%.2fx", rate))
                Slider(
                    value = rate, onValueChange = { rate = it; Prefs.setRate(context, it) },
                    valueRange = 0.6f..1.8f, modifier = Modifier.weight(1f).padding(start = 12.dp),
                )
            }

            HorizontalDivider()

            // There is no exchange connection here, so a position cannot be
            // detected — and the analysts inventing one is exactly the bug this
            // field exists to kill. Empty means "not in a trade", and that is
            // stated to them explicitly rather than left to inference.
            OutlinedTextField(
                value = position,
                onValueChange = { position = it; Prefs.setPosition(context, it) },
                label = { Text(stringResource(R.string.position)) },
                supportingText = { Text(stringResource(R.string.position_hint)) },
                modifier = Modifier.fillMaxWidth(),
            )

            HorizontalDivider()

            OutlinedTextField(
                value = symbol, onValueChange = { symbol = it.uppercase() },
                label = { Text(stringResource(R.string.symbol)) },
                supportingText = { Text(stringResource(R.string.symbol_hint)) },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Checkbox(checked = pinSymbol, onCheckedChange = { pinSymbol = it })
                Text(stringResource(R.string.pin_symbol), modifier = Modifier.weight(1f))
            }
            OutlinedTextField(
                value = interval, onValueChange = { interval = it },
                label = { Text(stringResource(R.string.interval)) },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
            )

            Button(
                onClick = {
                    // manual = pinned. Off by default so the screen decides.
                    OverlayRepository.setSymbol(symbol, interval, manual = pinSymbol)
                    val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                        as MediaProjectionManager
                    // Must be re-requested on every start — Android never
                    // persists this grant.
                    projectionLauncher.launch(mpm.createScreenCaptureIntent())
                },
                enabled = !running,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.start)) }

            OutlinedButton(
                onClick = {
                    context.startService(
                        Intent(context, OverlayService::class.java)
                            .setAction(OverlayService.ACTION_STOP)
                    )
                    running = false
                },
                enabled = running, modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.stop)) }

            Text(stringResource(R.string.talk_hint), style = MaterialTheme.typography.bodySmall)

            HorizontalDivider()
            Text(
                stringResource(R.string.disclaimer),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Start,
            )
        }
    }
}

@Composable
private fun PermissionRow(label: String, granted: Boolean, onGrant: () -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.weight(1f))
        if (granted) Text("✓") else TextButton(onClick = onGrant) { Text(stringResource(R.string.grant)) }
    }
}

@Composable
private fun stringResource(id: Int): String = LocalContext.current.getString(id)

/** Named separately because the constant does not exist below API 33. */
private const val NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"

/** A permission that does not exist on this API level is implicitly held. */
/** Android exposes this only as a colon-separated string of component names. */
private fun isAccessibilityOn(context: Context): Boolean = runCatching {
    val want = context.packageName + "/" +
        com.heavyguard.overlay.vision.ChartAccessibilityService::class.java.name
    Settings.Secure.getString(
        context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
    ).orEmpty().split(':').any { it.equals(want, ignoreCase = true) }
}.getOrDefault(false)

private fun hasPermission(context: Context, permission: String): Boolean {
    if (permission == NOTIFICATIONS && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
    return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
