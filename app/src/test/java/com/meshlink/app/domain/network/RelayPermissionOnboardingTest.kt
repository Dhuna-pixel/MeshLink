package com.meshlink.app.domain.network

import com.meshlink.app.data.preferences.AppPreferencesStore
import com.meshlink.app.data.preferences.PreferenceStorage
import org.junit.Assert.*
import org.junit.Test

class RelayPermissionOnboardingTest {
    private class Memory : PreferenceStorage {
        val values = mutableMapOf<String, String>()
        override fun get(key: String) = values[key]
        override fun put(key: String, value: String) { values[key] = value }
    }

    @Test fun showsOnFirstLauncherOpenWhenAnyPermissionMissing() {
        val incomplete = RelayReadiness(sdkInt = 34, bluetoothPermitted = false, batteryUnrestricted = false)
        assertTrue(RelayPermissionOnboarding.shouldShowOnFirstLaunch(true, false, incomplete))
        assertFalse(RelayPermissionOnboarding.shouldShowOnFirstLaunch(false, false, incomplete))
        assertFalse(RelayPermissionOnboarding.shouldShowOnFirstLaunch(true, true, incomplete))

        val complete = RelayReadiness(
            sdkInt = 34, bluetoothSupported = true, bluetoothPermitted = true,
            backgroundLocationGranted = true, bluetoothEnabled = true,
            notificationsGranted = true, batteryUnrestricted = true, overlayPermitted = true
        )
        assertFalse(RelayPermissionOnboarding.shouldShowOnFirstLaunch(true, false, complete))
    }

    @Test fun android14WalksThroughBluetoothNotificationsBatteryEnableAndStart() {
        val attempted = mutableSetOf<OnboardingStep>()
        var state = RelayReadiness(
            sdkInt = 34, bluetoothSupported = true, bluetoothPermitted = false,
            backgroundLocationGranted = true, bluetoothEnabled = false,
            notificationsGranted = false, batteryUnrestricted = false
        )

        assertEquals(OnboardingStep.BLUETOOTH_PERMISSIONS, RelayPermissionOnboarding.nextStep(state, false, attempted))
        attempted.add(OnboardingStep.BLUETOOTH_PERMISSIONS)
        state = state.copy(bluetoothPermitted = true)

        assertEquals(OnboardingStep.NOTIFICATIONS, RelayPermissionOnboarding.nextStep(state, false, attempted))
        attempted.add(OnboardingStep.NOTIFICATIONS)
        state = state.copy(notificationsGranted = true)

        assertEquals(OnboardingStep.BATTERY_UNRESTRICTED, RelayPermissionOnboarding.nextStep(state, false, attempted))
        attempted.add(OnboardingStep.BATTERY_UNRESTRICTED)
        state = state.copy(batteryUnrestricted = true)

        assertEquals(OnboardingStep.OVERLAY_POPUP, RelayPermissionOnboarding.nextStep(state, false, attempted))
        attempted.add(OnboardingStep.OVERLAY_POPUP)
        state = state.copy(overlayPermitted = true)

        assertEquals(OnboardingStep.ENABLE_BLUETOOTH, RelayPermissionOnboarding.nextStep(state, false, attempted))
        attempted.add(OnboardingStep.ENABLE_BLUETOOTH)
        state = state.copy(bluetoothEnabled = true)

        assertEquals(OnboardingStep.START_MESH, RelayPermissionOnboarding.nextStep(state, false, attempted))
        attempted.add(OnboardingStep.START_MESH)

        assertEquals(OnboardingStep.DONE, RelayPermissionOnboarding.nextStep(state, true, attempted))
    }

    @Test fun android11RequestsBackgroundLocationOnlyAfterForegroundLocationGranted() {
        val attempted = mutableSetOf<OnboardingStep>()
        var state = RelayReadiness(
            sdkInt = 30, bluetoothSupported = true, bluetoothPermitted = false,
            backgroundLocationGranted = false, bluetoothEnabled = true,
            notificationsGranted = true, batteryUnrestricted = true, overlayPermitted = true
        )
        assertEquals(OnboardingStep.BLUETOOTH_PERMISSIONS, RelayPermissionOnboarding.nextStep(state, false, attempted))
        attempted.add(OnboardingStep.BLUETOOTH_PERMISSIONS)
        // If user denied foreground location, do NOT ask for background location
        assertEquals(OnboardingStep.DONE, RelayPermissionOnboarding.nextStep(state, false, attempted))

        // If user granted foreground location, next step MUST be BACKGROUND_LOCATION ("Allow all the time")
        state = state.copy(bluetoothPermitted = true)
        assertEquals(OnboardingStep.BACKGROUND_LOCATION, RelayPermissionOnboarding.nextStep(state, false, attempted))
    }

    @Test fun declinedStepNeverLoopsInfinitely() {
        val attempted = mutableSetOf<OnboardingStep>()
        val state = RelayReadiness(
            sdkInt = 34, bluetoothSupported = true, bluetoothPermitted = true,
            bluetoothEnabled = true, notificationsGranted = false, batteryUnrestricted = false
        )
        assertEquals(OnboardingStep.NOTIFICATIONS, RelayPermissionOnboarding.nextStep(state, false, attempted))
        attempted.add(OnboardingStep.NOTIFICATIONS) // User declined notifications

        assertEquals(OnboardingStep.BATTERY_UNRESTRICTED, RelayPermissionOnboarding.nextStep(state, false, attempted))
        attempted.add(OnboardingStep.BATTERY_UNRESTRICTED) // User declined battery exemption

        assertEquals(OnboardingStep.OVERLAY_POPUP, RelayPermissionOnboarding.nextStep(state, false, attempted))
        attempted.add(OnboardingStep.OVERLAY_POPUP) // User declined overlay permission

        assertEquals(OnboardingStep.START_MESH, RelayPermissionOnboarding.nextStep(state, false, attempted))
        attempted.add(OnboardingStep.START_MESH)

        assertEquals(OnboardingStep.DONE, RelayPermissionOnboarding.nextStep(state, false, attempted))
    }

    @Test fun onboardingCompletedPersistsInPreferences() {
        val storage = Memory()
        val store = AppPreferencesStore(storage)
        assertFalse(store.state.value.onboardingCompleted)
        assertFalse(store.state.value.profileCreated)
        store.markProfileCreated()
        assertTrue(AppPreferencesStore(storage).state.value.profileCreated)
        store.markOnboardingCompleted()
        assertTrue(AppPreferencesStore(storage).state.value.onboardingCompleted)
    }
}
