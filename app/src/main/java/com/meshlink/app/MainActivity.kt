package com.meshlink.app

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.content.res.Configuration
import android.net.Uri
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.meshlink.app.data.notifications.AndroidMessageNotifier
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import com.meshlink.app.data.repository.TransportMode
import com.meshlink.app.domain.network.BluetoothReadiness
import com.meshlink.app.domain.network.NetworkingStartup
import com.meshlink.app.domain.network.StartupAction
import com.meshlink.app.presentation.viewmodels.MeshViewModel
import com.meshlink.app.ui.screens.MainScreen
import com.meshlink.app.ui.theme.MeshLinkTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val viewModel: MeshViewModel by viewModels {
        MeshViewModel.provideFactory((application as MeshLinkApp).meshRepository)
    }
    private var enableTimeout: Job? = null
    private var promptedBtEnableThisSession = false
    private var onboardingRunning = false
    private val attemptedOnboardingSteps = mutableSetOf<com.meshlink.app.domain.network.OnboardingStep>()
    private var checkedFirstLaunchOnboarding = false

    private val backgroundLocationRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        refreshRelayReadiness()
        if (onboardingRunning) advanceOnboarding()
    }
    private val batteryExemptionRequest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        refreshRelayReadiness()
        if (onboardingRunning) advanceOnboarding()
    }
    private val overlayPermissionRequest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        refreshRelayReadiness()
        if (onboardingRunning) advanceOnboarding()
    }
    private val notificationPermissionRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        viewModel.notificationPromptPending = false
        viewModel.refreshNotificationStatus()
        refreshRelayReadiness()
        if (onboardingRunning) advanceOnboarding()
    }
    private fun requestMessageNotifications() {
        val preferences = viewModel.preferences.value
        if (Build.VERSION.SDK_INT < 33 || !preferences.notificationsEnabled || preferences.notificationPermissionAsked || viewModel.notificationPromptPending) return
        if (ContextCompat.checkSelfPermission(this,Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        viewModel.markNotificationPermissionAsked()
        viewModel.notificationPromptPending = true
        notificationPermissionRequest.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    private fun openSystemNotificationSettings() {
        val settings = if (Build.VERSION.SDK_INT >= 26) Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,packageName)
            else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:$packageName"))
        startActivity(settings)
    }
    private fun openBatteryOptimizationSettings() {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        runCatching { batteryExemptionRequest.launch(direct) }.onFailure {
            val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            runCatching { startActivity(fallback) }.onFailure {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        }
    }
    private fun openOverlayPermissionSettings() {
        val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
        runCatching { overlayPermissionRequest.launch(intent) }.onFailure {
            openAppInfoSettings()
        }
    }
    private fun openAppInfoSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }
    private fun openFullScreenIntentSettings() {
        if (Build.VERSION.SDK_INT >= 34) {
            val intent = Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName"))
            runCatching { startActivity(intent) }.onFailure { openSystemNotificationSettings() }
        } else {
            openSystemNotificationSettings()
        }
    }
    private fun testBluetoothOffPopup() {
        if (!com.meshlink.app.service.BluetoothOffOverlay.show(this, isPreview = true)) {
            startActivity(
                Intent(this, BluetoothOffPopupActivity::class.java)
                    .putExtra(BluetoothOffPopupActivity.EXTRA_PREVIEW, true)
            )
        }
    }
    private fun relayReadiness(): com.meshlink.app.domain.network.RelayReadiness {
        val bt = readiness()
        val bgLocation = if (Build.VERSION.SDK_INT in 29..30) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
        } else true
        val notif = if (Build.VERSION.SDK_INT >= 33) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        val battery = pm?.isIgnoringBatteryOptimizations(packageName) == true
        val overlay = Settings.canDrawOverlays(this)
        return com.meshlink.app.domain.network.RelayReadiness(
            sdkInt = Build.VERSION.SDK_INT,
            bluetoothSupported = bt.supported,
            bluetoothPermitted = bt.permitted,
            backgroundLocationGranted = bgLocation,
            bluetoothEnabled = bt.enabled,
            notificationsGranted = notif,
            batteryUnrestricted = battery,
            overlayPermitted = overlay
        )
    }
    private fun refreshRelayReadiness(): com.meshlink.app.domain.network.RelayReadiness =
        relayReadiness().also(viewModel::updateRelayReadiness)

    private fun startEmergencyOnboardingFlow() {
        viewModel.setAlwaysOnMesh(true)
        onboardingRunning = true
        attemptedOnboardingSteps.clear()
        advanceOnboarding()
    }

    private fun advanceOnboarding() {
        val current = refreshRelayReadiness()
        val step = com.meshlink.app.domain.network.RelayPermissionOnboarding.nextStep(
            readiness = current,
            isMeshActive = viewModel.uiState.value.isNetworkingActive,
            attempted = attemptedOnboardingSteps
        )
        attemptedOnboardingSteps.add(step)
        when (step) {
            com.meshlink.app.domain.network.OnboardingStep.BLUETOOTH_PERMISSIONS -> {
                permissionRequest.launch(permissions())
            }
            com.meshlink.app.domain.network.OnboardingStep.BACKGROUND_LOCATION -> {
                if (Build.VERSION.SDK_INT >= 29) {
                    backgroundLocationRequest.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                } else advanceOnboarding()
            }
            com.meshlink.app.domain.network.OnboardingStep.NOTIFICATIONS -> {
                if (Build.VERSION.SDK_INT >= 33) {
                    viewModel.markNotificationPermissionAsked()
                    viewModel.notificationPromptPending = true
                    notificationPermissionRequest.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else advanceOnboarding()
            }
            com.meshlink.app.domain.network.OnboardingStep.BATTERY_UNRESTRICTED -> {
                val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                runCatching { batteryExemptionRequest.launch(direct) }.onFailure { advanceOnboarding() }
            }
            com.meshlink.app.domain.network.OnboardingStep.OVERLAY_POPUP -> {
                val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                runCatching { overlayPermissionRequest.launch(intent) }.onFailure { advanceOnboarding() }
            }
            com.meshlink.app.domain.network.OnboardingStep.ENABLE_BLUETOOTH -> {
                runCatching { enableRequest.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
                    .onFailure { advanceOnboarding() }
            }
            com.meshlink.app.domain.network.OnboardingStep.START_MESH -> {
                onboardingRunning = false
                viewModel.completeEmergencyOnboarding()
                perform(viewModel.startup.request(readiness(), viewModel.uiState.value.isNetworkingActive))
            }
            com.meshlink.app.domain.network.OnboardingStep.DONE -> {
                onboardingRunning = false
                viewModel.completeEmergencyOnboarding()
            }
        }
    }
    private fun handleEmergencyEnableIntent(intent: Intent?) {
        when (intent?.action) {
            com.meshlink.app.service.MeshAlwaysOnReceiver.ACTION_ENABLE_BLUETOOTH -> {
                promptedBtEnableThisSession = false
                viewModel.setShowBluetoothOffWarning(false)
                if (!viewModel.uiState.value.isNetworkingActive && !viewModel.startup.busy) {
                    perform(viewModel.startup.request(readiness(), viewModel.uiState.value.isNetworkingActive))
                }
            }
            com.meshlink.app.service.MeshAlwaysOnReceiver.ACTION_SHOW_BLUETOOTH_WARNING -> {
                if (!readiness().enabled) {
                    viewModel.setShowBluetoothOffWarning(true)
                }
            }
        }
    }
    private fun ensureAlwaysOnMesh() {
        val ready = readiness()
        val alwaysOn = viewModel.preferences.value.alwaysOnMesh
        val stopped = viewModel.isExplicitlyStopped()
        val running = viewModel.uiState.value.isNetworkingActive
        val busy = viewModel.startup.busy
        if (com.meshlink.app.domain.network.AlwaysOnMeshPolicy.shouldAutoStartOnResume(alwaysOn, stopped, running, busy, ready)) {
            viewModel.setShowBluetoothOffWarning(false)
            perform(viewModel.startup.request(ready, running))
        } else if (com.meshlink.app.domain.network.AlwaysOnMeshPolicy.shouldPromptBluetoothEnable(alwaysOn, stopped, running, busy, promptedBtEnableThisSession, ready)) {
            promptedBtEnableThisSession = true
            viewModel.setShowBluetoothOffWarning(true)
        }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        AndroidMessageNotifier.target(intent)?.let(viewModel::openNotification)
        handleEmergencyEnableIntent(intent)
    }
    private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshRelayReadiness()
        if (onboardingRunning) {
            advanceOnboarding()
        } else {
            perform(viewModel.startup.permissionsResult(readiness()))
        }
    }
    private val enableRequest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        refreshRelayReadiness()
        if (onboardingRunning) {
            if (result.resultCode == Activity.RESULT_OK && !readiness().enabled) {
                // Bluetooth adapter is turning on asynchronously; bluetoothReceiver will resume.
                onboardingRunning = false
                viewModel.completeEmergencyOnboarding()
                perform(viewModel.startup.request(readiness(), viewModel.uiState.value.isNetworkingActive))
            } else {
                advanceOnboarding()
            }
        } else {
            perform(viewModel.startup.enableResult(result.resultCode == Activity.RESULT_OK, readiness()))
            awaitBluetoothIfNeeded()
        }
    }
    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val ready = readiness()
            perform(viewModel.startup.bluetoothChanged(ready))
            val btState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
            val alwaysOn = viewModel.preferences.value.alwaysOnMesh && !viewModel.isExplicitlyStopped()
            if (btState == BluetoothAdapter.STATE_TURNING_OFF || btState == BluetoothAdapter.STATE_OFF) {
                if (alwaysOn) {
                    promptedBtEnableThisSession = true
                    val shownOverlay = com.meshlink.app.service.BluetoothOffOverlay.show(this@MainActivity)
                    if (!shownOverlay && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        viewModel.setShowBluetoothOffWarning(true)
                    }
                } else if (btState == BluetoothAdapter.STATE_OFF && viewModel.uiState.value.isNetworkingActive) {
                    viewModel.stopNetworking()
                }
            } else if (btState == BluetoothAdapter.STATE_ON) {
                promptedBtEnableThisSession = false
                com.meshlink.app.service.BluetoothOffOverlay.dismiss(this@MainActivity)
                viewModel.setShowBluetoothOffWarning(false)
                if (com.meshlink.app.domain.network.AlwaysOnMeshPolicy.shouldAutoRecoverOnBluetoothOn(
                        alwaysOn = viewModel.preferences.value.alwaysOnMesh,
                        explicitlyStopped = viewModel.isExplicitlyStopped(),
                        isRunning = viewModel.uiState.value.isNetworkingActive,
                        readiness = ready
                    ) && !viewModel.startup.busy
                ) {
                    perform(viewModel.startup.request(ready, false))
                }
            }
        }
    }
    private fun permissions(): Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= 31) {
            add(Manifest.permission.BLUETOOTH_CONNECT); add(Manifest.permission.BLUETOOTH_SCAN); add(Manifest.permission.BLUETOOTH_ADVERTISE)
        } else { add(Manifest.permission.ACCESS_FINE_LOCATION); add(Manifest.permission.ACCESS_COARSE_LOCATION) }

    }.distinct().toTypedArray()
    private fun readiness(): BluetoothReadiness {
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        val supported = adapter != null && packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
        val permitted = permissions().all { ContextCompat.checkSelfPermission(this,it) == PackageManager.PERMISSION_GRANTED }
        val enabled = if (permitted) try { adapter?.isEnabled == true } catch (_: SecurityException) { false } else false
        return BluetoothReadiness(supported,permitted,enabled)
    }
    private fun toggleNetworking() {
        if (viewModel.startup.busy) return
        if (viewModel.uiState.value.isNetworkingActive) {
            viewModel.startup.cancel(); viewModel.syncStartup(); viewModel.stopNetworking()
        } else perform(viewModel.startup.request(readiness()))
    }
    private fun perform(action: StartupAction) {
        try {
            when(action) {
                StartupAction.REQUEST_PERMISSIONS -> permissionRequest.launch(permissions())
                StartupAction.REQUEST_ENABLE -> enableRequest.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                StartupAction.START -> startWhenResumed()
                StartupAction.NONE -> Unit
            }
        } catch (e: Exception) {
            viewModel.startup.cancel("Unable to open the Bluetooth system prompt: ${e.message}. Enable Bluetooth in Settings, then tap Start.")
        }
        viewModel.syncStartup()
    }
    private fun startWhenResumed() {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (viewModel.startup.phase != NetworkingStartup.Phase.STARTING) return
        enableTimeout?.cancel()
        val ready = readiness()
        if (!ready.permitted || !ready.enabled) viewModel.startup.cancel("Bluetooth or permissions changed. Tap Start to try again.")
        else {
            try {
                viewModel.startApprovedNetworking()
                viewModel.startup.finished()
                requestMessageNotifications()
            } catch (e: RuntimeException) {
                viewModel.startup.cancel("Android could not start mesh networking. Check Bluetooth permissions and tap Start again.")
            }
        }
        viewModel.syncStartup()
    }
    private fun awaitBluetoothIfNeeded() {
        if (viewModel.startup.phase != NetworkingStartup.Phase.WAITING_FOR_ON) return
        enableTimeout?.cancel()
        enableTimeout = lifecycleScope.launch {
            delay(15_000)
            if (viewModel.startup.phase == NetworkingStartup.Phase.WAITING_FOR_ON) {
                viewModel.startup.cancel("Bluetooth did not turn on in time. Tap Start to retry."); viewModel.syncStartup()
            }
        }
    }
    override fun onPostResume() {
        super.onPostResume()
        startWhenResumed()
        awaitBluetoothIfNeeded()
        viewModel.refreshNotificationStatus()
        val currentRelay = refreshRelayReadiness()
        if (currentRelay.bluetoothEnabled) {
            com.meshlink.app.service.BluetoothOffOverlay.dismiss(this)
            viewModel.setShowBluetoothOffWarning(false)
        }
        if (!checkedFirstLaunchOnboarding) {
            checkedFirstLaunchOnboarding = true
            val fromLauncher = intent?.hasCategory(Intent.CATEGORY_LAUNCHER) == true
            if (fromLauncher && !viewModel.preferences.value.profileCreated) {
                viewModel.setShowProfileSetup(true)
            } else if (com.meshlink.app.domain.network.RelayPermissionOnboarding.shouldShowOnFirstLaunch(
                    launchedFromLauncher = fromLauncher,
                    onboardingCompleted = viewModel.preferences.value.onboardingCompleted,
                    readiness = currentRelay
                )
            ) {
                viewModel.setShowEmergencyOnboarding(true)
            }
        }
        if (!viewModel.uiState.value.showProfileSetup && !viewModel.uiState.value.showEmergencyOnboarding && !onboardingRunning) {
            ensureAlwaysOnMesh()
        }
    }
    override fun onDestroy() { unregisterReceiver(bluetoothReceiver); super.onDestroy() }
    override fun onCreate(savedInstanceState: Bundle?) {
        val savedPreferences = (application as MeshLinkApp).meshRepository.appPreferences.state.value
        val systemDark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        setTheme(if (savedPreferences.theme.isDark(systemDark)) R.style.Theme_MeshLink_Dark else R.style.Theme_MeshLink_Light)
        super.onCreate(savedInstanceState)
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        if (savedInstanceState == null) {
            AndroidMessageNotifier.target(intent)?.let(viewModel::openNotification)
            handleEmergencyEnableIntent(intent)
        }
        // Activity Result can arrive while STARTED; onPostResume may precede Lifecycle ON_RESUME.
        lifecycle.addObserver(LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    viewModel.setAppForeground(true)
                    startWhenResumed()
                }
                Lifecycle.Event.ON_PAUSE -> viewModel.setAppForeground(false)
                else -> Unit
            }
        })
        ContextCompat.registerReceiver(this, bluetoothReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED)
        setContent {
            val preferences by viewModel.preferences.collectAsState()
            MeshLinkTheme(darkTheme = preferences.theme.isDark(isSystemInDarkTheme())) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    MainScreen(
                        viewModel = viewModel,
                        onToggleNetworking = ::toggleNetworking,
                        onNotificationPermission = ::requestMessageNotifications,
                        onSystemNotificationSettings = ::openSystemNotificationSettings,
                        onBatteryOptimizationSettings = ::openBatteryOptimizationSettings,
                        onAlwaysOnToggled = { enabled ->
                            viewModel.setAlwaysOnMesh(enabled)
                            if (enabled) {
                                promptedBtEnableThisSession = false
                                ensureAlwaysOnMesh()
                            }
                        },
                        onEnableAlwaysOnPermissions = ::startEmergencyOnboardingFlow,
                        onDismissEmergencyOnboarding = {
                            onboardingRunning = false
                            viewModel.completeEmergencyOnboarding()
                        },
                        onOpenEmergencyOnboarding = {
                            refreshRelayReadiness()
                            viewModel.setShowEmergencyOnboarding(true)
                        },
                        onEnableBluetoothFromWarning = {
                            viewModel.setShowBluetoothOffWarning(false)
                            perform(viewModel.startup.request(readiness(), viewModel.uiState.value.isNetworkingActive))
                        },
                        onDismissBluetoothWarning = {
                            viewModel.setShowBluetoothOffWarning(false)
                        },
                        onOverlayPermissionSettings = ::openOverlayPermissionSettings,
                        onAppInfoSettings = ::openAppInfoSettings,
                        onFullScreenAlertSettings = ::openFullScreenIntentSettings,
                        onTestEmergencyPopup = ::testBluetoothOffPopup,
                        onCompleteProfileSetup = { nickname, about ->
                            viewModel.completeProfileSetup(nickname, about)
                            val relay = refreshRelayReadiness()
                            if (!viewModel.preferences.value.onboardingCompleted && !relay.fullyReady) {
                                viewModel.setShowEmergencyOnboarding(true)
                            } else {
                                ensureAlwaysOnMesh()
                            }
                        }
                    )
                }
            }
        }
    }
}
