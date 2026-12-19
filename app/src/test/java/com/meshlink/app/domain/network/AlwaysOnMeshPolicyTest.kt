package com.meshlink.app.domain.network

import com.meshlink.app.data.preferences.AppPreferencesStore
import com.meshlink.app.data.preferences.PreferenceStorage
import org.junit.Assert.*
import org.junit.Test

class AlwaysOnMeshPolicyTest {
    private class Memory : PreferenceStorage {
        val values = mutableMapOf<String, String>()
        override fun get(key: String) = values[key]
        override fun put(key: String, value: String) { values[key] = value }
    }

    private val ready = BluetoothReadiness(supported = true, permitted = true, enabled = true)
    private val btOff = BluetoothReadiness(supported = true, permitted = true, enabled = false)

    @Test fun autoStartsOnResumeWhenEnabledAndNotExplicitlyStopped() {
        assertTrue(AlwaysOnMeshPolicy.shouldAutoStartOnResume(true, false, false, false, ready))
        assertFalse(AlwaysOnMeshPolicy.shouldAutoStartOnResume(false, false, false, false, ready))
        assertFalse(AlwaysOnMeshPolicy.shouldAutoStartOnResume(true, true, false, false, ready))
        assertFalse(AlwaysOnMeshPolicy.shouldAutoStartOnResume(true, false, true, false, ready))
        assertFalse(AlwaysOnMeshPolicy.shouldAutoStartOnResume(true, false, false, false, btOff))
    }

    @Test fun promptsBluetoothEnableOnceWhenBluetoothIsOff() {
        assertTrue(AlwaysOnMeshPolicy.shouldPromptBluetoothEnable(true, false, false, false, false, btOff))
        assertFalse(AlwaysOnMeshPolicy.shouldPromptBluetoothEnable(true, false, false, false, true, btOff))
        assertFalse(AlwaysOnMeshPolicy.shouldPromptBluetoothEnable(true, true, false, false, false, btOff))
        assertFalse(AlwaysOnMeshPolicy.shouldPromptBluetoothEnable(true, false, false, false, false, ready))
    }

    @Test fun autoRecoversWhenBluetoothTurnsBackOn() {
        assertTrue(AlwaysOnMeshPolicy.shouldAutoRecoverOnBluetoothOn(true, false, false, ready))
        assertFalse(AlwaysOnMeshPolicy.shouldAutoRecoverOnBluetoothOn(true, true, false, ready))
        assertFalse(AlwaysOnMeshPolicy.shouldAutoRecoverOnBluetoothOn(false, false, false, ready))
    }

    @Test fun boundedTransportDropRecoveryRespectsCooldownAndExplicitStop() {
        assertTrue(
            AlwaysOnMeshPolicy.shouldRecoverDroppedTransport(
                alwaysOn = true, explicitlyStopped = false, serviceRunning = true,
                transportRunning = false, bluetoothEnabled = true, nowMs = 10_000, lastAttemptMs = 0
            )
        )
        assertFalse(
            AlwaysOnMeshPolicy.shouldRecoverDroppedTransport(
                alwaysOn = true, explicitlyStopped = false, serviceRunning = true,
                transportRunning = false, bluetoothEnabled = true, nowMs = 12_000, lastAttemptMs = 10_000
            )
        )
        assertFalse(
            AlwaysOnMeshPolicy.shouldRecoverDroppedTransport(
                alwaysOn = true, explicitlyStopped = true, serviceRunning = true,
                transportRunning = false, bluetoothEnabled = true, nowMs = 20_000, lastAttemptMs = 0
            )
        )
    }

    @Test fun alwaysOnPreferenceDefaultsTrueAndPersists() {
        val storage = Memory()
        val store = AppPreferencesStore(storage)
        assertTrue(store.state.value.alwaysOnMesh)
        store.setAlwaysOnMesh(false)
        assertFalse(AppPreferencesStore(storage).state.value.alwaysOnMesh)
        store.setAlwaysOnMesh(true)
        assertTrue(AppPreferencesStore(storage).state.value.alwaysOnMesh)
    }
}
