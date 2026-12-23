package com.eyue.reader.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import java.util.UUID

enum class SpeechApiProtocol { OPENAI, MIMO, DEEPSEEK, GEMINI, ELEVENLABS, AZURE_OPENAI }

private val AZURE_API_VERSION = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}(?:-preview(?:\\.[0-9]+)?)?")

class AiSpeechConfig(val url: String, val key: String, val model: String, val voice: String, val instructions: String = "",
    val protocol: SpeechApiProtocol = SpeechApiProtocol.OPENAI, val name: String = "默认配置", val id: String = UUID.randomUUID().toString(),
    val rolePromptEnabled: Boolean = false) {
    val endpoint: String
    val audioExtension: String
    val supportsRolePrompt: Boolean
    val activeRolePromptEnabled: Boolean get() = rolePromptEnabled && supportsRolePrompt
    val voiceDesign get() = protocol == SpeechApiProtocol.MIMO && model == "mimo-v2.5-tts-voicedesign"
    init {
        val address = url.toHttpUrlOrNull()
        val isAzure = protocol == SpeechApiProtocol.AZURE_OPENAI
        val apiVersion = if (isAzure) address?.queryParameter("api-version") else null
        require(url.length <= 4096 && address != null && address.username.isEmpty() && address.password.isEmpty() && address.fragment == null &&
            (if (isAzure) address.queryParameterNames.all { it == "api-version" } && apiVersion != null && AZURE_API_VERSION.matches(apiVersion)
            else address.query == null)) { "请输入有效的语音接口 HTTP/HTTPS 地址" }
        require(key.length <= 4096 && key.none { it == '\r' || it == '\n' }) { "API 密钥无效" }
        require(model.length <= 256 && voice.length <= 256) { "模型名称或声音 ID 过长" }
        require(protocol == SpeechApiProtocol.DEEPSEEK || model.isNotBlank()) { "请输入模型名称" }
        val addressHost = address.host
        require(!voiceDesign || instructions.isNotBlank()) { "请填写音色描述与朗读风格" }
        require(name.isNotBlank()) { "请输入配置名称" }
        require(instructions.length <= 16_384 && name.length <= 100 && id.isNotBlank() && id.length <= 100) { "配置名称或朗读风格过长" }
        require(protocol != SpeechApiProtocol.MIMO || model != "mimo-v2.5-tts-voiceclone") { "当前不支持需要音频样本的音色复刻模型" }
        require(protocol != SpeechApiProtocol.ELEVENLABS || voice.isNotBlank()) { "请输入 ElevenLabs 声音 ID" }
        require(!isAzure || model.isNotBlank()) { "请输入 Azure OpenAI 部署名称" }
        audioExtension = if (protocol == SpeechApiProtocol.MIMO || protocol == SpeechApiProtocol.DEEPSEEK ||
            protocol == SpeechApiProtocol.GEMINI) "wav" else "mp3"
        supportsRolePrompt = protocol == SpeechApiProtocol.OPENAI || protocol == SpeechApiProtocol.MIMO ||
            protocol == SpeechApiProtocol.AZURE_OPENAI
        val path = address.encodedPath.trimEnd('/')
        endpoint = when (protocol) {
            SpeechApiProtocol.OPENAI -> {
                val suffix = "/audio/speech"
                when {
                    path.endsWith(suffix) -> address.toString().trimEnd('/')
                    path.isEmpty() -> address.newBuilder().encodedPath("/v1$suffix").build().toString()
                    path.endsWith("/v1") -> address.newBuilder().encodedPath(path + suffix).build().toString()
                    else -> address.toString()
                }
            }
            SpeechApiProtocol.MIMO -> {
                val suffix = "/chat/completions"
                when {
                    path.endsWith(suffix) -> address.toString().trimEnd('/')
                    path.isEmpty() -> address.newBuilder().encodedPath("/v1$suffix").build().toString()
                    path.endsWith("/v1") -> address.newBuilder().encodedPath(path + suffix).build().toString()
                    else -> address.toString()
                }
            }
            SpeechApiProtocol.DEEPSEEK -> {
                val suffix = "/tools/tts"
                when {
                    path == suffix || path == "/v1$suffix" -> address.toString().trimEnd('/')
                    path.isEmpty() -> address.newBuilder().encodedPath("/v1$suffix").build().toString()
                    path == "/v1" -> address.newBuilder().encodedPath(path + suffix).build().toString()
                    else -> throw IllegalArgumentException("DeepSeek 地址需填写服务根地址、/v1 或完整 /v1/tools/tts 地址")
                }
            }
            SpeechApiProtocol.GEMINI -> {
                val generated = "/models/${model.trim()}:generateContent"
                when {
                    path.endsWith(generated) -> address.toString().trimEnd('/')
                    path.isEmpty() || path == "/v1beta" -> address.newBuilder().encodedPath("/v1beta$generated").build().toString()
                    path == "/v1beta/models" -> address.newBuilder().encodedPath(path + generated).build().toString()
                    else -> throw IllegalArgumentException("Gemini 地址需填写服务根地址或完整 models/{model}:generateContent 地址")
                }
            }
            SpeechApiProtocol.ELEVENLABS -> {
                val suffix = "/text-to-speech/${voice.trim()}"
                when {
                    path.endsWith(suffix) -> address.newBuilder().encodedPath(path).query(null).build().toString()
                    path.isEmpty() || path == "/v1" -> address.newBuilder().encodedPath("/v1$suffix").query(null).build().toString()
                    else -> throw IllegalArgumentException("ElevenLabs 地址需填写服务根地址或完整 text-to-speech/{voice_id} 地址")
                }
            }
            SpeechApiProtocol.AZURE_OPENAI -> {
                val deployment = model.trim()
                val suffix = "/openai/deployments/$deployment/audio/speech"
                val cleaned = address.newBuilder().query(null)
                when {
                    path.endsWith(suffix) -> cleaned.encodedQuery("api-version=$apiVersion").build().toString()
                    path.isEmpty() || path == "/v1" -> cleaned.encodedPath("/openai/deployments/$deployment/audio/speech")
                        .encodedQuery("api-version=$apiVersion").build().toString()
                    else -> throw IllegalArgumentException("Azure OpenAI 地址需填写服务根地址或完整 deployments 地址")
                }
            }
        }
    }
    override fun toString() = "AiSpeechConfig(redacted)"
    fun request(text: String, roleInstructions: String = ""): ByteArray {
        val matchedRole = roleInstructions.takeIf { activeRolePromptEnabled && it.isNotBlank() }
        val effectiveInstructions = if (matchedRole != null) {
            listOf(matchedRole, instructions.takeIf(String::isNotBlank)?.let {
                "通用朗读风格（不得覆盖本段角色音色）：\n$it"
            }).filterNotNull().joinToString("\n\n")
        } else instructions.takeIf(String::isNotBlank).orEmpty()
        val request = JSONObject()
        if (protocol != SpeechApiProtocol.DEEPSEEK) request.put("model", model)
        when (protocol) {
            SpeechApiProtocol.MIMO -> {
                val messages = JSONArray()
                if (effectiveInstructions.isNotBlank()) messages.put(JSONObject().put("role", "user").put("content", effectiveInstructions.trim()))
                messages.put(JSONObject().put("role", "assistant").put("content", text))
                val audio = JSONObject().put("format", "wav")
                if (voiceDesign) {
                    audio.put("optimize_text_preview", false)
                } else {
                    // The preset-voice model requires audio.voice; older ERead profiles could save it blank.
                    audio.put("voice", voice.trim().ifBlank { "mimo_default" })
                }
                request.put("messages", messages).put("audio", audio).put("stream", false)
            }
            SpeechApiProtocol.DEEPSEEK -> {
                request.put("text", text).put("voice_id", voice.trim().ifBlank { "stella" }).put("format", "wav")
            }
            SpeechApiProtocol.GEMINI -> {
                val speechConfig = JSONObject().put("voiceConfig", JSONObject().put("prebuiltVoiceConfig",
                    JSONObject().put("voiceName", voice.trim().ifBlank { "Kore" })))
                val generationConfig = JSONObject().put("responseModalities", JSONArray().put("AUDIO"))
                    .put("speechConfig", speechConfig)
                request.put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text)))))
                    .put("generationConfig", generationConfig)
            }
            SpeechApiProtocol.ELEVENLABS -> {
                request.put("text", text).put("model_id", model.trim())
            }
            SpeechApiProtocol.OPENAI, SpeechApiProtocol.AZURE_OPENAI -> {
                request.put("voice", voice).put("input", text).put("response_format", "mp3")
                if (effectiveInstructions.isNotBlank()) request.put("instructions", effectiveInstructions.trim())
            }
        }
        return request.toString().toByteArray(Charsets.UTF_8)
    }
    internal fun toJson(): JSONObject = JSONObject().put("url", url).put("key", key).put("model", model).put("voice", voice)
        .put("instructions", instructions).put("protocol", protocol.name).put("name", name).put("id", id)
        .put("rolePromptEnabled", rolePromptEnabled)
    companion object {
        internal fun fromJson(json: JSONObject): AiSpeechConfig {
            val config = AiSpeechConfig(json.getString("url"), json.getString("key"),
                json.getString("model"), json.optString("voice", ""), json.optString("instructions", ""),
                SpeechApiProtocol.valueOf(json.optString("protocol", "OPENAI")), json.optString("name", "默认配置"),
                json.optString("id", "legacy"), json.optBoolean("rolePromptEnabled", false))
            return migrateLegacyOfficialMimo(config)
        }

        /**
         * Older ERead releases could save the official MiMo service as an OpenAI-compatible
         * audio/speech profile. MiMo uses chat/completions and chat messages instead. Migrate
         * only known MiMo model IDs on the official HTTPS host so a private gateway keeps
         * the protocol it was explicitly saved with.
         */
        private fun migrateLegacyOfficialMimo(config: AiSpeechConfig): AiSpeechConfig {
            if (config.protocol != SpeechApiProtocol.OPENAI || config.model !in setOf(
                    "mimo-v2.5-tts", "mimo-v2.5-tts-voicedesign")) return config
            if (config.model == "mimo-v2.5-tts-voicedesign" && config.instructions.isBlank()) return config
            val address = config.url.toHttpUrlOrNull() ?: return config
            if (!address.isHttps || address.host != "api.xiaomimimo.com") return config
            val path = address.encodedPath.trimEnd('/')
            val migratedPath = when (path) {
                "", "/v1" -> path
                "/v1/audio/speech" -> "/v1"
                "/v1/chat/completions" -> path
                else -> return config
            }
            val migratedUrl = address.newBuilder().encodedPath(migratedPath).build().toString()
            return AiSpeechConfig(migratedUrl, config.key, config.model, config.voice, config.instructions,
                SpeechApiProtocol.MIMO, config.name, config.id, config.rolePromptEnabled)
        }
    }
}

internal class AiSpeechProfiles(val configurations: List<AiSpeechConfig>, val selectedId: String?) {
    fun selected() = configurations.firstOrNull { it.id == selectedId } ?: configurations.firstOrNull()
    fun toJson() = JSONObject().put("version", 2).put("selectedId", selectedId)
        .put("configurations", JSONArray().apply { configurations.forEach { put(it.toJson()) } })
    companion object {
        fun fromJson(json: JSONObject): AiSpeechProfiles {
            if (!json.has("configurations")) {
                val legacy = AiSpeechConfig.fromJson(json)
                return AiSpeechProfiles(listOf(legacy), legacy.id)
            }
            val entries = json.getJSONArray("configurations")
            require(entries.length() <= 100) { "AI 语音配置数量过多" }
            return AiSpeechProfiles(List(entries.length()) { AiSpeechConfig.fromJson(entries.getJSONObject(it)) }, json.optString("selectedId", ""))
        }
    }
}

/** A blank password may reuse only this profile's credentials for the same API service. */
internal fun resolveAiSpeechConfigDraft(draft: AiSpeechConfig, profiles: List<AiSpeechConfig>): AiSpeechConfig {
    if (draft.key.isNotBlank()) return draft
    val previous = profiles.firstOrNull { it.id == draft.id } ?: return draft
    val oldAddress = previous.endpoint.toHttpUrlOrNull() ?: return draft
    val newAddress = draft.endpoint.toHttpUrlOrNull() ?: return draft
    if (oldAddress.scheme != newAddress.scheme || oldAddress.host != newAddress.host || oldAddress.port != newAddress.port) return draft
    fun servicePath(path: String): String? {
        val trimmed = path.trimEnd('/')
        return when {
            trimmed.endsWith("/audio/speech") -> trimmed.removeSuffix("/audio/speech")
            trimmed.endsWith("/chat/completions") -> trimmed.removeSuffix("/chat/completions")
            trimmed.endsWith("/tools/tts") -> trimmed.removeSuffix("/tools/tts")
            trimmed.endsWith(":generateContent") -> trimmed.substringBeforeLast("/models/")
            trimmed.contains("/text-to-speech/") -> trimmed.substringBefore("/text-to-speech/")
            else -> null
        }
    }
    if (oldAddress.encodedPath != newAddress.encodedPath &&
        (servicePath(oldAddress.encodedPath) == null || servicePath(oldAddress.encodedPath) != servicePath(newAddress.encodedPath))) return draft
    return AiSpeechConfig(draft.url, previous.key, draft.model, draft.voice, draft.instructions, draft.protocol, draft.name, draft.id, draft.rolePromptEnabled)
}

internal val AiSpeechConfig.requiresApiKey: Boolean
    get() = endpoint.toHttpUrlOrNull()?.host == when (protocol) {
        SpeechApiProtocol.MIMO -> "api.xiaomimimo.com"
        SpeechApiProtocol.DEEPSEEK -> "api.deepseek.com"
        else -> null
    }

/** API credentials stay on this phone and are never included in book backups. */
class AiSpeechConfigStore(context: Context, private val secretKey: (() -> SecretKey)? = null) {
    private val file = AtomicFile(File(context.filesDir, "ai-speech.encrypted"))
    private fun key(): SecretKey {
        secretKey?.let { return it() }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey("EReadAiSpeech", null) as? SecretKey ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("EReadAiSpeech", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    private fun readProfiles(): AiSpeechProfiles {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return AiSpeechProfiles(emptyList(), null)
        val bytes = file.readFully()
        require(bytes.size > 12) { "AI 语音配置无法读取，请重新保存" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        val json = JSONObject(cipher.doFinal(bytes.copyOfRange(12, bytes.size)).toString(Charsets.UTF_8))
        return AiSpeechProfiles.fromJson(json)
    }
    fun read(): AiSpeechConfig? = synchronized(lock) { readProfiles().selected() }
    fun profiles(): List<AiSpeechConfig> = synchronized(lock) { readProfiles().configurations }
    fun resolve(draft: AiSpeechConfig): AiSpeechConfig = synchronized(lock) { resolveAiSpeechConfigDraft(draft, readProfiles().configurations) }
    fun select(id: String) = synchronized(lock) {
        val profiles = readProfiles()
        require(profiles.configurations.any { it.id == id }) { "AI 语音配置不存在" }
        writeProfiles(AiSpeechProfiles(profiles.configurations, id))
    }
    fun delete(id: String) = synchronized(lock) {
        val profiles = readProfiles()
        val removedIndex = profiles.configurations.indexOfFirst { it.id == id }
        require(removedIndex >= 0) { "AI 语音配置不存在" }
        val remaining = profiles.configurations.filterNot { it.id == id }
        val selectedId = if (profiles.selectedId != id && remaining.any { it.id == profiles.selectedId }) {
            profiles.selectedId
        } else {
            remaining.getOrNull(removedIndex.coerceAtMost(remaining.lastIndex))?.id
        }
        writeProfiles(AiSpeechProfiles(remaining, selectedId))
    }
    fun write(config: AiSpeechConfig) = save(config)
    fun save(config: AiSpeechConfig) = synchronized(lock) {
        val profiles = readProfiles().configurations
        val saved = resolveAiSpeechConfigDraft(config, profiles)
        val configurations = profiles.filterNot { it.id == config.id } + saved
        require(configurations.size <= 100) { "最多保存 100 条 AI 语音配置" }
        writeProfiles(AiSpeechProfiles(configurations, config.id))
    }
    private fun writeProfiles(profiles: AiSpeechProfiles) {
        val json = profiles.toJson()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val bytes = cipher.iv + cipher.doFinal(json.toString().toByteArray())
        val output = file.startWrite()
        try { output.write(bytes); file.finishWrite(output) } catch (error: Exception) { file.failWrite(output); throw error }
    }
    companion object { private val lock = Any() }
}
