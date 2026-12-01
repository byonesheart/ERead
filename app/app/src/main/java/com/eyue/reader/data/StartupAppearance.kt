package com.eyue.reader.data

import android.content.Context

/** A small startup snapshot avoids parsing the whole library on the main thread. */
internal class StartupAppearance(context: Context) {
    private val prefs = context.getSharedPreferences("startup_appearance", 0)
    val available get() = prefs.contains("theme")
    fun read() = LibraryState(
        appTheme = AppThemeStyle.entries.firstOrNull { it.name == prefs.getString("theme", null) } ?: AppThemeStyle.CLASSIC,
        themeMode = ThemeMode.entries.firstOrNull { it.name == prefs.getString("mode", null) } ?: ThemeMode.SYSTEM,
        einkMode = prefs.getBoolean("eink", false))
    fun save(state: LibraryState) {
        if (available && prefs.getString("theme", null) == state.appTheme.name &&
            prefs.getString("mode", null) == state.themeMode.name && prefs.getBoolean("eink", false) == state.einkMode) return
        prefs.edit().putString("theme", state.appTheme.name).putString("mode", state.themeMode.name)
            .putBoolean("eink", state.einkMode).apply()
    }
}
