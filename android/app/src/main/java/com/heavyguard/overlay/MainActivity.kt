package com.heavyguard.overlay

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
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
 * Setup screen. Three permissions have to be granted before the overlay can
 * run, and two of them cannot be requested the normal way:
 *
 *  - SYSTEM_ALERT_WINDOW is granted from a Settings screen, not a dialog.
 *  - MediaProjection consent is a system dialog that MUST be re-shown every
 *    time the capture starts. There is no "remember this" — that is an
 *    Android privacy guarantee, not something to engineer around.
 *  - POST_NOTIFICATIONS (API 33+) gates the foreground-service notification.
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
    var canOverlay by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var running by remember { mutableStateOf(false) }
    var symbol by remember { mutableStateOf("BTCUSDT") }
    var interval by remember { mutableStateOf("15m") }
    var position by remember { mutableStateOf(Prefs.position(context)) }
    var canNotify by remember { mutableStateOf(hasNotificationPermission(context)) }

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        // The service starts either way — the notification just won't show.
        // But the row has to reflect reality, or a permission the user already
        // granted still reads as outstanding and they keep tapping it.
        canNotify = granted
    }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        // A denied consent is a normal outcome, not an error — start the
        // overlay anyway in API-only mode. Everything except symbol
        // auto-detection still works.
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

    val overlayLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { canOverlay = Settings.canDrawOverlays(context) }

    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.app_name)) }) }) { pad ->
        Column(
            Modifier.padding(pad).padding(20.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(stringResource(R.string.setup_intro), style = MaterialTheme.typography.bodyMedium)

            // 1 — overlay permission
            PermissionRow(
                label = stringResource(R.string.perm_overlay),
                granted = canOverlay,
                onGrant = {
                    overlayLauncher.launch(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${context.packageName}"),
                        )
                    )
                },
            )

            // 2 — notification permission (API 33+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                PermissionRow(
                    label = stringResource(R.string.perm_notifications),
                    granted = canNotify,
                    onGrant = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                )
            }

            HorizontalDivider()

            // Where the banner sits is a real decision, not decoration: the
            // strip blocks touches for whatever is under it, because trading
            // apps ignore any touch that another window obscures.
            Text(stringResource(R.string.position), style = MaterialTheme.typography.labelLarge)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                val options = listOf(
                    Prefs.POS_TOP to stringResource(R.string.position_top),
                    Prefs.POS_BOTTOM to stringResource(R.string.position_bottom),
                )
                options.forEachIndexed { index, (value, label) ->
                    SegmentedButton(
                        selected = position == value,
                        onClick = { position = value; Prefs.setPosition(context, value) },
                        shape = SegmentedButtonDefaults.itemShape(index, options.size),
                    ) { Text(label) }
                }
            }
            Text(
                stringResource(R.string.position_hint),
                style = MaterialTheme.typography.bodySmall,
            )

            HorizontalDivider()

            OutlinedTextField(
                value = symbol, onValueChange = { symbol = it.uppercase() },
                label = { Text(stringResource(R.string.symbol)) },
                supportingText = { Text(stringResource(R.string.symbol_hint)) },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = interval, onValueChange = { interval = it },
                label = { Text(stringResource(R.string.interval)) },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
            )

            Button(
                onClick = {
                    OverlayRepository.setSymbol(symbol, interval)
                    val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                        as MediaProjectionManager
                    // Must be re-requested on every start — Android never
                    // persists this grant.
                    projectionLauncher.launch(mpm.createScreenCaptureIntent())
                },
                enabled = canOverlay && !running,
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

/** Below API 33 the notification permission does not exist and is implicitly held. */
private fun hasNotificationPermission(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
