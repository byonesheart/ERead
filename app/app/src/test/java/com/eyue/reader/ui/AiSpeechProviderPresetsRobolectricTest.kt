package com.eyue.reader.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.eyue.reader.data.AiSpeechConfig
import com.eyue.reader.data.AiSpeechProviderPresets
import com.eyue.reader.data.SpeechApiProtocol
import com.eyue.reader.data.SpeechEngine
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AiSpeechProviderPresetsRobolectricTest {
    @get:Rule val compose = createComposeRule()
    private val config = AiSpeechConfig("https://voice.example.org/v1", "secret", "tts", "voice", name = "日常朗读", id = "first")

    @Test fun everyPresetFillsAnEditableValidConfiguration() {
        var saved: AiSpeechConfig? = null
        compose.setContent { MaterialTheme { SpeechEngineSettings(SpeechEngine.AI, config, {}, { _, _, _, _, _ -> },
            onSaveProfile = { saved = it }) } }
        compose.onNodeWithTag("ai_speech_settings").performClick()
        AiSpeechProviderPresets.forEach { preset ->
            compose.onNodeWithTag("ai_provider_presets").performScrollTo().performClick()
            compose.onNodeWithTag("ai_provider_${preset.id}").performClick()
            compose.onNodeWithTag("ai_profile_name").assertTextContains(preset.label)
            compose.onNodeWithTag("ai_speech_url").assertTextContains(preset.url)
            if (preset.protocol == SpeechApiProtocol.DEEPSEEK) {
                compose.onNodeWithTag("ai_speech_model").assertDoesNotExist()
            } else {
                compose.onNodeWithTag("ai_speech_model").performScrollTo().assertTextContains(preset.model)
            }
            if (preset.voice.isNotBlank()) compose.onNodeWithTag("ai_speech_voice").performScrollTo().assertTextContains(preset.voice)
            compose.onNodeWithText("保存并启用").assertIsEnabled()
            compose.onNodeWithText("保存并启用").performClick()
            compose.runOnIdle {
                assertEquals(preset.url, saved?.url)
                assertEquals(preset.model, saved?.model)
                assertEquals(preset.protocol, saved?.protocol)
            }
            compose.onNodeWithTag("ai_speech_settings").performClick()
        }
    }

    @Test fun providerPresetValuesCanBeEditedBeforeSaving() {
        var saved: AiSpeechConfig? = null
        compose.setContent { MaterialTheme { SpeechEngineSettings(SpeechEngine.AI, config, {}, { _, _, _, _, _ -> },
            onSaveProfile = { saved = it }) } }
        compose.onNodeWithTag("ai_speech_settings").performClick()
        compose.onNodeWithTag("ai_provider_presets").performScrollTo().performClick()
        compose.onNodeWithTag("ai_provider_mimo").performClick()
        compose.onNodeWithTag("ai_speech_url").performTextReplacement("https://proxy.example.org/v1")
        compose.onNodeWithTag("ai_speech_model").performScrollTo().performTextReplacement("custom-tts")
        compose.onNodeWithTag("ai_speech_voice").performScrollTo().performTextReplacement("narrator")
        compose.onNodeWithText("保存并启用").performClick()
        compose.runOnIdle {
            assertEquals("https://proxy.example.org/v1", saved?.url)
            assertEquals("custom-tts", saved?.model)
            assertEquals("narrator", saved?.voice)
            assertEquals("MiMo", saved?.name)
            assertEquals(SpeechApiProtocol.MIMO, saved?.protocol)
        }
    }
}
