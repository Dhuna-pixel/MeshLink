package com.meshlink.app.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.meshlink.app.MainActivity
import com.meshlink.app.R

/**
 * Keeps Always-on Emergency Mesh resilient across Bluetooth toggles, device reboots, and app updates.
 * Note: Android 13+ does not allow apps to silently toggle Bluetooth ON without user consent,
 * so when Bluetooth is switched off we alert the user immediately with a 1-tap enable action
 * and automatically resume the mesh the instant Bluetooth turns back on.
 */
class MeshAlwaysOnReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val prefs = context.getSharedPreferences("mesh_settings", Context.MODE_PRIVATE)
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            prefs.edit().putString("always_on_mesh", "true").putBoolean("mesh_explicitly_stopped", false).apply()
        }
        val alwaysOn = prefs.getString("always_on_mesh", "true") != "false"
        val explicitlyStopped = prefs.getBoolean("mesh_explicitly_stopped", false)
        if (!alwaysOn || explicitlyStopped) return

        when (action) {
            BluetoothAdapter.ACTION_STATE_CHANGED -> {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
                if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
                    val overlayShown = BluetoothOffOverlay.show(context)
                    if (!overlayShown && state == BluetoothAdapter.STATE_OFF) {
                        postBluetoothOffAlert(context)
                    }
                } else if (state == BluetoothAdapter.STATE_ON) {
                    BluetoothOffOverlay.dismiss(context)
                    cancelAlert(context)
                    tryStartMeshService(context)
                }
            }
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                if (isBluetoothReady(context)) {
                    tryStartMeshService(context)
                } else {
                    postBluetoothOffAlert(context, "Phone restarted — tap to activate MeshLink emergency mesh")
                }
            }
        }
    }

    private fun tryStartMeshService(context: Context) {
        if (!hasBluetoothPermissions(context)) {
            postBluetoothOffAlert(context, "Bluetooth permissions needed — tap to resume MeshLink")
            return
        }
        try {
            ContextCompat.startForegroundService(context, Intent(context, MeshNetworkingService::class.java))
        } catch (_: Exception) {
            // Android 14+ may restrict background connectedDevice FGS starts after reboot.
            postBluetoothOffAlert(context, "Tap to resume MeshLink Always-on Emergency Mesh")
        }
    }

    private fun isBluetoothReady(context: Context): Boolean {
        if (!hasBluetoothPermissions(context)) return false
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return false
        return try { adapter.isEnabled } catch (_: SecurityException) { false }
    }

    private fun hasBluetoothPermissions(context: Context): Boolean {
        val perms = if (Build.VERSION.SDK_INT >= 31) {
            listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return perms.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
    }

    companion object {
        const val ALERT_CHANNEL = "mesh_emergency_alerts_v2"
        const val ALERT_NOTIFICATION_ID = 7042
        const val ACTION_ENABLE_BLUETOOTH = "com.meshlink.app.ENABLE_BLUETOOTH_MESH"
        const val ACTION_SHOW_BLUETOOTH_WARNING = "com.meshlink.app.SHOW_BLUETOOTH_WARNING"

        fun postBluetoothOffAlert(
            context: Context,
            body: String = "Without Bluetooth, you are off the emergency mesh. Keeping Bluetooth on lets your phone receive emergency messages and act as a relay node for people nearby without internet."
        ) {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= 26) {
                manager.createNotificationChannel(
                    NotificationChannel(ALERT_CHANNEL, "Emergency Mesh Alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                        description = "Heads-up alerts when Bluetooth turns off while Always-on Emergency Mesh is active"
                        enableVibration(true)
                    }
                )
            }
            val popupIntent = Intent(context, com.meshlink.app.BluetoothOffPopupActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val popupPending = PendingIntent.getActivity(
                context,
                44,
                popupIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val enableIntent = Intent(context, com.meshlink.app.BluetoothOffPopupActivity::class.java)
                .putExtra(com.meshlink.app.BluetoothOffPopupActivity.EXTRA_AUTO_ENABLE, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val enablePending = PendingIntent.getActivity(
                context,
                42,
                enableIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(context, ALERT_CHANNEL)
                .setSmallIcon(R.drawable.ic_message_notification)
                .setContentTitle("Bluetooth off — You left the emergency mesh")
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setAutoCancel(true)
                .setContentIntent(popupPending)
                .setFullScreenIntent(popupPending, true)
                .addAction(0, "Turn Bluetooth On", enablePending)
                .build()
            try {
                manager.notify(ALERT_NOTIFICATION_ID, notification)
            } catch (_: SecurityException) {
                // Notification permission may have been revoked.
            }
        }

        fun cancelAlert(context: Context) {
            BluetoothOffOverlay.dismiss(context)
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            manager.cancel(ALERT_NOTIFICATION_ID)
        }
    }
}
