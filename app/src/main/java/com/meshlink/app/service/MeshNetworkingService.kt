package com.meshlink.app.service

import android.app.*
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.*
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.meshlink.app.MainActivity
import com.meshlink.app.MeshLinkApp
import com.meshlink.app.R
import com.meshlink.app.domain.network.AlwaysOnMeshPolicy
import com.meshlink.app.domain.network.MeshSession
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine

/** The application repository is shared with the UI; only this service owns its active lease. */
class MeshNetworkingService : Service() {
    private val repository get() = (application as MeshLinkApp).meshRepository
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var session: MeshSession
    private var registered = false
    private var waitingForBluetooth = false
    private var monitorJob: Job? = null

    private fun isAlwaysOn(): Boolean =
        AlwaysOnMeshPolicy.shouldStayAliveWhileBluetoothOff(
            alwaysOn = repository.appPreferences.state.value.alwaysOnMesh,
            explicitlyStopped = repository.isExplicitlyStopped()
        )

    private fun isBluetoothEnabled(): Boolean {
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return false
        return try { adapter.isEnabled } catch (_: SecurityException) { false }
    }

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
            when (state) {
                BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> {
                    if (isAlwaysOn()) {
                        waitingForBluetooth = true
                        session.stop()
                        repository.bluetoothStatus.value = "Bluetooth off — waiting to auto-resume emergency mesh"
                        getSystemService(NotificationManager::class.java)
                            .notify(NOTIFICATION, notification(0, pausedForBluetooth = true))
                        val overlayShown = BluetoothOffOverlay.show(this@MeshNetworkingService)
                        if (!overlayShown && state == BluetoothAdapter.STATE_OFF) {
                            MeshAlwaysOnReceiver.postBluetoothOffAlert(this@MeshNetworkingService)
                        }
                    } else {
                        repository.bluetoothStatus.value = "Off — tap Start after enabling Bluetooth"
                        shutdown()
                    }
                }
                BluetoothAdapter.STATE_ON -> {
                    BluetoothOffOverlay.dismiss(this@MeshNetworkingService)
                    MeshAlwaysOnReceiver.cancelAlert(this@MeshNetworkingService)
                    if (waitingForBluetooth && isAlwaysOn()) {
                        waitingForBluetooth = false
                        repository.bluetoothStatus.value = "On — resuming emergency mesh"
                        session.start()
                        getSystemService(NotificationManager::class.java)
                            .notify(NOTIFICATION, notification(repository.connectedNodes.value.size, pausedForBluetooth = false))
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        session = MeshSession({ repository.startNetworking() }, { repository.stopNetworking() })
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Mesh networking", NotificationManager.IMPORTANCE_LOW))
        ContextCompat.registerReceiver(this, bluetoothReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED)
        registered = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            repository.markExplicitlyStopped(true)
            shutdown()
            return START_NOT_STICKY
        }
        // Null intent means Android restarted a START_STICKY service after process kill.
        if (intent == null && !isAlwaysOn()) {
            shutdown()
            return START_NOT_STICKY
        }
        try {
            repository.isMeshServiceRunning = true
            val btOn = isBluetoothEnabled()
            waitingForBluetooth = !btOn
            ServiceCompat.startForeground(
                this,
                NOTIFICATION,
                notification(repository.connectedNodes.value.size, pausedForBluetooth = !btOn),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
            )
            if (btOn) {
                MeshAlwaysOnReceiver.cancelAlert(this)
                if (!session.active) session.start()
            } else if (!isAlwaysOn()) {
                repository.bluetoothStatus.value = "Off — tap Start after enabling Bluetooth"
                shutdown()
                return START_NOT_STICKY
            } else {
                repository.bluetoothStatus.value = "Bluetooth off — waiting to auto-resume emergency mesh"
                if (!BluetoothOffOverlay.show(this)) {
                    MeshAlwaysOnReceiver.postBluetoothOffAlert(this)
                }
            }

            if (monitorJob == null) {
                monitorJob = scope.launch {
                    combine(repository.connectedNodes, repository.isNetworkingActive) { nodes, active -> nodes.size to active }
                        .collect { (count, active) ->
                            if (waitingForBluetooth && isAlwaysOn()) {
                                getSystemService(NotificationManager::class.java)
                                    .notify(NOTIFICATION, notification(0, pausedForBluetooth = true))
                            } else if (!active) {
                                // Identity/demo reconfiguration can synchronously replace the transport.
                                delay(250)
                                if (!repository.isNetworkingActive.value && !waitingForBluetooth) {
                                    if (!isAlwaysOn()) shutdown()
                                }
                            } else {
                                getSystemService(NotificationManager::class.java)
                                    .notify(NOTIFICATION, notification(count, pausedForBluetooth = false))
                            }
                        }
                }
            }
        } catch (error: Exception) {
            repository.bluetoothStatus.value = "Networking stopped: ${error.message}"
            shutdown()
            return START_NOT_STICKY
        }
        return if (isAlwaysOn()) START_STICKY else START_NOT_STICKY
    }

    private fun notification(neighbors: Int, pausedForBluetooth: Boolean = false): Notification {
        val open = PendingIntent.getActivity(this, 40, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 41, Intent(this, MeshNetworkingService::class.java).setAction(STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val enableBt = PendingIntent.getActivity(
            this,
            43,
            Intent(this, MainActivity::class.java)
                .setAction(MeshAlwaysOnReceiver.ACTION_ENABLE_BLUETOOTH)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val alwaysOn = repository.appPreferences.state.value.alwaysOnMesh
        val title = when {
            pausedForBluetooth -> "MeshLink — Bluetooth OFF (Mesh paused)"
            alwaysOn -> "MeshLink — Emergency Mesh always on"
            else -> "MeshLink — Mesh networking active"
        }
        val text = when {
            pausedForBluetooth -> "Tap Turn Bluetooth On to resume offline mesh"
            else -> "Connected neighbors: $neighbors"
        }
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_message_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(if (pausedForBluetooth) enableBt else open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
        if (pausedForBluetooth) {
            builder.addAction(0, "Turn Bluetooth On", enableBt)
        } else {
            builder.addAction(0, "Open MeshLink", open)
        }
        return builder.addAction(0, "Stop Networking", stop).build()
    }

    private fun shutdown() {
        waitingForBluetooth = false
        repository.isMeshServiceRunning = false
        session.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        if (registered) unregisterReceiver(bluetoothReceiver)
        waitingForBluetooth = false
        repository.isMeshServiceRunning = false
        session.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep the emergency mesh foreground service running even if the user swipes the app from Recents.
        if (isAlwaysOn()) {
            runCatching {
                ContextCompat.startForegroundService(applicationContext, Intent(applicationContext, MeshNetworkingService::class.java))
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL = "mesh_networking"
        private const val NOTIFICATION = 7041
        private const val STOP = "com.meshlink.app.STOP_NETWORKING"
    }
}
