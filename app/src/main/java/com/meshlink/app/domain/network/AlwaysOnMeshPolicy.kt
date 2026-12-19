package com.meshlink.app.domain.network

/**
 * Pure policy rules for Always-on Emergency Mesh mode.
 * Governs automatic startup, Bluetooth-off alerting, automatic Bluetooth-on recovery,
 * and bounded transport self-healing while honoring explicit user stops.
 */
object AlwaysOnMeshPolicy {
    const val RECOVERY_COOLDOWN_MS = 5_000L

    fun shouldAutoStartOnResume(
        alwaysOn: Boolean,
        explicitlyStopped: Boolean,
        isRunning: Boolean,
        startupBusy: Boolean,
        readiness: BluetoothReadiness
    ): Boolean = alwaysOn && !explicitlyStopped && !isRunning && !startupBusy &&
        readiness.supported && readiness.permitted && readiness.enabled

    fun shouldPromptBluetoothEnable(
        alwaysOn: Boolean,
        explicitlyStopped: Boolean,
        isRunning: Boolean,
        startupBusy: Boolean,
        alreadyPromptedThisCycle: Boolean,
        readiness: BluetoothReadiness
    ): Boolean = alwaysOn && !explicitlyStopped && !isRunning && !startupBusy && !alreadyPromptedThisCycle &&
        readiness.supported && readiness.permitted && !readiness.enabled

    fun shouldAutoRecoverOnBluetoothOn(
        alwaysOn: Boolean,
        explicitlyStopped: Boolean,
        isRunning: Boolean,
        readiness: BluetoothReadiness
    ): Boolean = alwaysOn && !explicitlyStopped && !isRunning &&
        readiness.supported && readiness.permitted && readiness.enabled

    fun shouldStayAliveWhileBluetoothOff(
        alwaysOn: Boolean,
        explicitlyStopped: Boolean
    ): Boolean = alwaysOn && !explicitlyStopped

    fun shouldRecoverDroppedTransport(
        alwaysOn: Boolean,
        explicitlyStopped: Boolean,
        serviceRunning: Boolean,
        transportRunning: Boolean,
        bluetoothEnabled: Boolean,
        nowMs: Long,
        lastAttemptMs: Long,
        cooldownMs: Long = RECOVERY_COOLDOWN_MS
    ): Boolean = alwaysOn && !explicitlyStopped && serviceRunning && !transportRunning && bluetoothEnabled &&
        (nowMs - lastAttemptMs) >= cooldownMs
}
