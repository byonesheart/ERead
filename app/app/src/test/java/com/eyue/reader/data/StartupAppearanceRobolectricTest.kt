package com.eyue.reader.data

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class StartupAppearanceRobolectricTest {
    @Test fun startupReadsTheLastSelectedAppearanceBeforeLoadingTheLibrary() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val first = StartupAppearance(context)
        first.save(LibraryState(appTheme = AppThemeStyle.XINGCAI, themeMode = ThemeMode.DARK, einkMode = true))
        val reopened = StartupAppearance(context)
        assertTrue(reopened.available)
        assertEquals(AppThemeStyle.XINGCAI, reopened.read().appTheme)
        assertEquals(ThemeMode.DARK, reopened.read().themeMode)
        assertTrue(reopened.read().einkMode)
    }
}
