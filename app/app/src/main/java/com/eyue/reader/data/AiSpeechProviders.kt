package com.eyue.reader.data

internal data class AiSpeechProviderPreset(
    val id: String,
    val label: String,
    val url: String,
    val model: String,
    val voice: String,
    val protocol: SpeechApiProtocol = SpeechApiProtocol.OPENAI,
    val instructions: String = ""
)

/** Common AI speech providers; values can be edited freely after selection. */
internal val AiSpeechProviderPresets = listOf(
    AiSpeechProviderPreset("openai", "OpenAI", "https://api.openai.com/v1", "gpt-4o-mini-tts", "alloy"),
    AiSpeechProviderPreset("mimo", "MiMo", "https://api.xiaomimimo.com/v1", "mimo-v2.5-tts", "mimo_default", SpeechApiProtocol.MIMO),
    AiSpeechProviderPreset("deepseek", "DeepSeek", "https://api.deepseek.com/v1", "", "stella", SpeechApiProtocol.DEEPSEEK),
    AiSpeechProviderPreset("gemini", "Gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash-preview-tts", "Kore", SpeechApiProtocol.GEMINI),
    AiSpeechProviderPreset("elevenlabs", "ElevenLabs", "https://api.elevenlabs.io/v1", "eleven_multilingual_v2", "21m00Tcm4TlvDq8ikWAM", SpeechApiProtocol.ELEVENLABS),
    AiSpeechProviderPreset("azure_openai", "Azure OpenAI", "https://YOUR-RESOURCE.openai.azure.com/?api-version=2025-03-01-preview", "gpt-4o-mini-tts", "alloy", SpeechApiProtocol.AZURE_OPENAI)
)
