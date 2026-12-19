package com.meshlink.app.domain.network

/**
 * Snapshot of all OS permissions and radio/power states required for MeshLink to operate
 * continuously as an emergency mesh relay node even when the app is closed.
 */
data class RelayReadiness(
    val sdkInt: Int = 34,
    val bluetoothSupported: Boolean = true,
    val bluetoothPermitted: Boolean = false,
    val backgroundLocationGranted: Boolean = true,
    val bluetoothEnabled: Boolean = false,
    val notificationsGranted: Boolean = true,
    val batteryUnrestricted: Boolean = false,
    val overlayPermitted: Boolean = false
) {
    val needsBackgroundLocation: Boolean get() = sdkInt in 29..30
    val needsNotificationsPermission: Boolean get() = sdkInt >= 33

    val essentialReady: Boolean
        get() = bluetoothSupported &&
            bluetoothPermitted &&
            bluetoothEnabled &&
            (!needsBackgroundLocation || backgroundLocationGranted)

    val fullyReady: Boolean
        get() = essentialReady &&
            (!needsNotificationsPermission || notificationsGranted) &&
            batteryUnrestricted &&
            overlayPermitted
}

enum class OnboardingStep {
    BLUETOOTH_PERMISSIONS,
    BACKGROUND_LOCATION,
    NOTIFICATIONS,
    BATTERY_UNRESTRICTED,
    OVERLAY_POPUP,
    ENABLE_BLUETOOTH,
    START_MESH,
    DONE
}

/**
 * Pure, deterministic step sequencer for first-launch Always-on Emergency Relay setup.
 * Ensures Android 10-11 background location is requested only AFTER foreground location,
 * and tracks [attempted] steps so declined prompts never cause an infinite loop.
 */
object RelayPermissionOnboarding {

    fun shouldShowOnFirstLaunch(
        launchedFromLauncher: Boolean,
        onboardingCompleted: Boolean,
        readiness: RelayReadiness
    ): Boolean = launchedFromLauncher && !onboardingCompleted && !readiness.fullyReady

    fun nextStep(
        readiness: RelayReadiness,
        isMeshActive: Boolean,
        attempted: Set<OnboardingStep>
    ): OnboardingStep {
        if (!readiness.bluetoothSupported) return OnboardingStep.DONE
        if (!readiness.bluetoothPermitted && OnboardingStep.BLUETOOTH_PERMISSIONS !in attempted) {
            return OnboardingStep.BLUETOOTH_PERMISSIONS
        }
        if (readiness.needsBackgroundLocation &&
            readiness.bluetoothPermitted &&
            !readiness.backgroundLocationGranted &&
            OnboardingStep.BACKGROUND_LOCATION !in attempted
        ) {
            return OnboardingStep.BACKGROUND_LOCATION
        }
        if (readiness.needsNotificationsPermission &&
            !readiness.notificationsGranted &&
            OnboardingStep.NOTIFICATIONS !in attempted
        ) {
            return OnboardingStep.NOTIFICATIONS
        }
        if (!readiness.batteryUnrestricted && OnboardingStep.BATTERY_UNRESTRICTED !in attempted) {
            return OnboardingStep.BATTERY_UNRESTRICTED
        }
        if (!readiness.overlayPermitted && OnboardingStep.OVERLAY_POPUP !in attempted) {
            return OnboardingStep.OVERLAY_POPUP
        }
        if (readiness.bluetoothPermitted &&
            !readiness.bluetoothEnabled &&
            OnboardingStep.ENABLE_BLUETOOTH !in attempted
        ) {
            return OnboardingStep.ENABLE_BLUETOOTH
        }
        if (readiness.bluetoothPermitted &&
            readiness.bluetoothEnabled &&
            !isMeshActive &&
            OnboardingStep.START_MESH !in attempted
        ) {
            return OnboardingStep.START_MESH
        }
        return OnboardingStep.DONE
    }
}
