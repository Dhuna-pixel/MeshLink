package com.meshlink.app

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.meshlink.app.service.BluetoothOffOverlay
import com.meshlink.app.service.MeshAlwaysOnReceiver
import com.meshlink.app.ui.components.BluetoothOffEmergencyDialog
import com.meshlink.app.ui.theme.MeshLinkTheme

/**
 * Translucent system dialog Activity shown over the lock screen or other apps
 * when Bluetooth is turned off (serves as full-screen alert target, BAL fallback,
 * and direct launcher for Android's official Bluetooth enable dialog).
 */
class BluetoothOffPopupActivity : ComponentActivity() {
    companion object {
        const val EXTRA_AUTO_ENABLE = "auto_enable_bluetooth"
        const val EXTRA_PREVIEW = "preview_popup"
    }

    private val enableBluetoothLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            runCatching { (application as MeshLinkApp).meshRepository.requestNetworkingStart() }
            finish()
        }
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED &&
                intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) == BluetoothAdapter.STATE_ON
            ) {
                BluetoothOffOverlay.dismiss(this@BluetoothOffPopupActivity)
                MeshAlwaysOnReceiver.cancelAlert(this@BluetoothOffPopupActivity)
                if (!intent.getBooleanExtra(EXTRA_PREVIEW, false)) finish()
            }
        }
    }

    private fun launchBluetoothEnable() {
        BluetoothOffOverlay.dismiss(this)
        runCatching {
            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        }.onFailure {
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        ContextCompat.registerReceiver(
            this,
            btReceiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED
        )

        if (intent.getBooleanExtra(EXTRA_AUTO_ENABLE, false)) {
            launchBluetoothEnable()
            return
        }

        val isPreview = intent.getBooleanExtra(EXTRA_PREVIEW, false)
        setContent {
            MeshLinkTheme(darkTheme = true) {
                BluetoothOffEmergencyDialog(
                    onTurnBluetoothOn = {
                        if (isPreview) finish() else launchBluetoothEnable()
                    },
                    onDismiss = { finish() }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_AUTO_ENABLE, false)) {
            launchBluetoothEnable()
        }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(btReceiver) }
        super.onDestroy()
    }
}
