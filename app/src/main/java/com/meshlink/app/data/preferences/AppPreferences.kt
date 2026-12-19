package com.meshlink.app.data.preferences

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Existing SharedPreferences architecture, abstracted for deterministic persistence tests. */
interface PreferenceStorage {
    fun get(key: String): String?
    fun put(key: String, value: String)
}

enum class ThemeMode(val label: String) {
    SYSTEM("System Default"), LIGHT("Light"), DARK("Dark");
    fun isDark(systemDark: Boolean) = when (this) { SYSTEM -> systemDark; LIGHT -> false; DARK -> true }
    companion object { fun parse(value: String?) = entries.firstOrNull { it.name == value } ?: SYSTEM }
}
data class AppPreferences(
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val notificationsEnabled: Boolean = true,
    val hideLockScreenPreview: Boolean = true,
    val notificationPermissionAsked: Boolean = false,
    val alwaysOnMesh: Boolean = true,
    val onboardingCompleted: Boolean = false,
    val readReceiptsEnabled: Boolean = true,
    val profileCreated: Boolean = false
)
class AppPreferencesStore(private val storage: PreferenceStorage) {
    private val _state = MutableStateFlow(AppPreferences(
        theme = ThemeMode.parse(storage.get("theme")),
        notificationsEnabled = storage.get("notifications") != "false",
        hideLockScreenPreview = storage.get("private_preview") != "false",
        notificationPermissionAsked = storage.get("notification_asked") == "true",
        alwaysOnMesh = storage.get("always_on_mesh") != "false",
        onboardingCompleted = storage.get("onboarding_completed_v2") == "true",
        readReceiptsEnabled = storage.get("read_receipts") != "false",
        profileCreated = storage.get("profile_created") == "true"
    ))
    val state = _state.asStateFlow()
    @Synchronized fun setTheme(mode: ThemeMode) { storage.put("theme",mode.name); _state.value = _state.value.copy(theme = mode) }
    @Synchronized fun setNotifications(enabled: Boolean) { storage.put("notifications",enabled.toString()); _state.value = _state.value.copy(notificationsEnabled = enabled) }
    @Synchronized fun setPrivatePreview(hide: Boolean) { storage.put("private_preview",hide.toString()); _state.value = _state.value.copy(hideLockScreenPreview = hide) }
    @Synchronized fun markPermissionAsked() { storage.put("notification_asked","true"); _state.value = _state.value.copy(notificationPermissionAsked = true) }
    @Synchronized fun setAlwaysOnMesh(enabled: Boolean) { storage.put("always_on_mesh", enabled.toString()); _state.value = _state.value.copy(alwaysOnMesh = enabled) }
    @Synchronized fun markOnboardingCompleted() { storage.put("onboarding_completed_v2", "true"); _state.value = _state.value.copy(onboardingCompleted = true) }
    @Synchronized fun setReadReceipts(enabled: Boolean) { storage.put("read_receipts", enabled.toString()); _state.value = _state.value.copy(readReceiptsEnabled = enabled) }
    @Synchronized fun markProfileCreated() { storage.put("profile_created", "true"); _state.value = _state.value.copy(profileCreated = true) }
}
