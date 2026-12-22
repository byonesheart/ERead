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
    AiSpeechProviderPreset("claude", "Claude", "https://api.anthropic.com/v1", "claude-3-5-haiku-latest", ""),
    AiSpeechProviderPreset("gemini", "Gemini", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.5-flash-preview-tts", "Kore"),
    AiSpeechProviderPreset("deepseek", "DeepSeek", "https://api.deepseek.com/v1", "deepseek-tts", ""),
    AiSpeechProviderPreset("glm", "智谱 GLM", "https://open.bigmodel.cn/api/paas/v4", "glm-4-voice", ""),
    AiSpeechProviderPreset("openrouter", "OpenRouter", "https://openrouter.ai/api/v1", "openai/gpt-4o-mini-tts", "alloy"),
    AiSpeechProviderPreset("aimlapi", "AI/ML API", "https://api.aimlapi.com/v1", "gpt-4o-mini-tts", "alloy")
)
