package com.eyue.reader.ui

import com.eyue.reader.ui.AppIcon as Icon

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.eyue.reader.data.AiSpeechConfig
import com.eyue.reader.data.AiSpeechProviderPresets
import com.eyue.reader.data.SpeechApiProtocol
import com.eyue.reader.data.SpeechEngine
import com.eyue.reader.data.SpeechRoleReference
import com.eyue.reader.data.requiresApiKey
import com.eyue.reader.data.resolveAiSpeechConfigDraft
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.UUID

internal fun safeAiSpeechTestMessage(message: String, secrets: List<String>): String {
    var safe = message
    secrets.filter { it.isNotBlank() }.distinct().forEach { secret -> safe = safe.replace(secret, "[已隐藏]", ignoreCase = true) }
    safe = safe.replace(Regex("(?i)bearer\\s+[^\\s,;\"']+"), "Bearer [已隐藏]")
        .replace(Regex("(?i)sk-[a-z0-9_-]+"), "[已隐藏]")
        .replace(Regex("[\\r\\n\\p{Cntrl}]+"), " ").trim()
    if (safe.contains('{') || safe.contains('<') || safe.startsWith('[') && !safe.startsWith("[已隐藏]")) {
        val code = Regex("\\b[45][0-9]{2}\\b").find(safe)?.value
        return (code?.let { "服务返回 $it，" } ?: "") + "请检查服务器地址、模型和密钥"
    }
    return safe.take(350).ifBlank { "连接失败，请检查地址、模型和密钥" }
}

@Composable internal fun SpeechEngineDialog(engine: SpeechEngine, config: AiSpeechConfig?,
    onEngine: (SpeechEngine) -> Unit, onSave: (String, String, String, String, String) -> Unit,
    onDismiss: () -> Unit, profiles: List<AiSpeechConfig> = emptyList(), onSelectProfile: (String) -> Unit = {},
    onSaveProfile: ((AiSpeechConfig) -> Unit)? = null,
    onTestConnection: (suspend (AiSpeechConfig) -> String)? = null,
    fallbackEnabled: Boolean = false, onFallbackEnabled: (Boolean) -> Unit = {}, onBookRoles: (() -> Unit)? = null,
    onDeleteProfile: ((String) -> Unit)? = null,
    voiceRoles: List<SpeechRoleReference> = emptyList(),
    onSaveProfileWithRoles: ((AiSpeechConfig, Set<String>) -> Unit)? = null) {
    AlertDialog(onDismissRequest = onDismiss, modifier = Modifier.testTag("speech_engine_dialog"), title = { Text("朗读设置") },
        text = { Column {
            SpeechEngineSettings(engine, config, onEngine, onSave, profiles, onSelectProfile, onSaveProfile, onTestConnection,
                fallbackEnabled, onFallbackEnabled, onDeleteProfile = onDeleteProfile, voiceRoles = voiceRoles,
                onSaveProfileWithRoles = onSaveProfileWithRoles)
            if (onBookRoles != null) OutlinedButton(onClick = onBookRoles, modifier = Modifier.fillMaxWidth().testTag("speech_book_roles")) {
                Text("本书角色音色")
            }
        } },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } })
}

@Composable internal fun SpeechEngineSettings(engine: SpeechEngine, config: AiSpeechConfig?,
    onEngine: (SpeechEngine) -> Unit, onSave: (String, String, String, String, String) -> Unit,
    profiles: List<AiSpeechConfig> = emptyList(), onSelectProfile: (String) -> Unit = {},
    onSaveProfile: ((AiSpeechConfig) -> Unit)? = null,
    onTestConnection: (suspend (AiSpeechConfig) -> String)? = null,
    fallbackEnabled: Boolean = false, onFallbackEnabled: (Boolean) -> Unit = {},
    onDeleteProfile: ((String) -> Unit)? = null,
    voiceRoles: List<SpeechRoleReference> = emptyList(),
    onSaveProfileWithRoles: ((AiSpeechConfig, Set<String>) -> Unit)? = null) {
    var showConfig by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(config) }
    var pendingDeletion by remember { mutableStateOf<AiSpeechConfig?>(null) }
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("朗读引擎", style = MaterialTheme.typography.titleSmall)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("当前使用：", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = {
                if (engine == SpeechEngine.AI) onEngine(SpeechEngine.SYSTEM)
                else if (config != null) onEngine(SpeechEngine.AI)
                else { editing = config; showConfig = true }
            }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp), modifier = Modifier.weight(1f).testTag("speech_engine_toggle")) {
                Text(if (engine == SpeechEngine.SYSTEM) "系统语音" else "AI 语音")
            }
            if (engine == SpeechEngine.AI) IconButton(onClick = { editing = config; showConfig = true },
                modifier = Modifier.testTag("ai_speech_settings")) {
                Icon(Icons.Outlined.Settings, contentDescription = "AI 语音配置")
            }
        }
        if (engine == SpeechEngine.AI) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("失败时使用系统语音", style = MaterialTheme.typography.bodyMedium)
                Text("同一段重试 3 次仍失败后替代该段，再继续 AI 朗读。", style = MaterialTheme.typography.bodySmall)
            }
            Switch(fallbackEnabled, onFallbackEnabled, modifier = Modifier.testTag("ai_speech_fallback"))
        }
    }
    if (showConfig) key(editing?.id) {
        var id by remember { mutableStateOf(editing?.id ?: UUID.randomUUID().toString()) }
        var name by remember { mutableStateOf(editing?.name ?: "") }
        var protocol by remember { mutableStateOf(editing?.protocol ?: SpeechApiProtocol.OPENAI) }
        var url by remember { mutableStateOf(editing?.url ?: "") }
        var apiKey by remember { mutableStateOf("") }
        var model by remember { mutableStateOf(editing?.model ?: "") }
        var voice by remember { mutableStateOf(editing?.voice ?: "") }
        var instructions by remember { mutableStateOf(editing?.instructions ?: "") }
        var rolePromptEnabled by remember { mutableStateOf(editing?.rolePromptEnabled ?: false) }
        var assignedRoleIds by remember(id, voiceRoles) {
            mutableStateOf(voiceRoles.filter { it.role.speechProfileId == id }.map { it.role.id }.toSet())
        }
        var providerMenu by remember { mutableStateOf(false) }
        var profileMenu by remember { mutableStateOf(false) }
        var roleMenu by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        var testJob by remember { mutableStateOf<Job?>(null) }
        var testGeneration by remember { mutableIntStateOf(0) }
        var testing by remember { mutableStateOf(false) }
        var testResult by remember { mutableStateOf<String?>(null) }
        var testFailed by remember { mutableStateOf(false) }
        fun clearTest() {
            testGeneration++
            testJob?.cancel(); testJob = null
            testing = false; testResult = null
        }
        DisposableEffect(Unit) { onDispose { testJob?.cancel() } }
        val voiceDesign = protocol == SpeechApiProtocol.MIMO && model.trim() == "mimo-v2.5-tts-voicedesign"
        val draftResult = remember(url, apiKey, model, voice, instructions, protocol, name, id, rolePromptEnabled) {
            runCatching { AiSpeechConfig(url.trim(), apiKey.trim(), model.trim(), voice.trim(), instructions.trim(), protocol, name.trim(), id, rolePromptEnabled) }
        }
        val draft = draftResult.getOrNull()
        val error = draftResult.exceptionOrNull()?.message
        val savedProfiles = profiles + listOfNotNull(config, editing)
        val savedKeyAvailable = draft?.let { candidate ->
            val withoutKey = AiSpeechConfig(candidate.url, "", candidate.model, candidate.voice, candidate.instructions,
                candidate.protocol, candidate.name, candidate.id, candidate.rolePromptEnabled)
            resolveAiSpeechConfigDraft(withoutKey, savedProfiles).key.isNotBlank()
        } ?: false
        val missingKey = draft?.requiresApiKey == true && apiKey.isBlank() && !savedKeyAvailable
        AlertDialog(onDismissRequest = { clearTest(); showConfig = false }, title = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("AI 语音配置")
                if (testing || testResult != null) Surface(Modifier.fillMaxWidth().testTag("ai_speech_test_status"),
                    shape = MaterialTheme.shapes.small,
                    color = if (testing) MaterialTheme.colorScheme.surfaceContainerHigh else if (testFailed)
                        MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer) {
                    if (testing) Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text("正在测试连接…", style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag("ai_speech_test_running").semantics { liveRegion = LiveRegionMode.Polite })
                    } else Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(if (testFailed) Icons.Outlined.ErrorOutline else Icons.Outlined.CheckCircle,
                            if (testFailed) "测试连接失败" else "测试连接成功", Modifier.size(24.dp)
                                .testTag(if (testFailed) "ai_speech_test_failed_icon" else "ai_speech_test_success_icon"),
                            tint = if (testFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(if (testFailed) "连接失败" else "连接成功", fontWeight = FontWeight.Bold,
                                color = if (testFailed) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onPrimaryContainer,
                                style = MaterialTheme.typography.bodyMedium)
                            Text(testResult.orEmpty(), modifier = Modifier.testTag("ai_speech_test_result")
                                .semantics { liveRegion = LiveRegionMode.Polite }, maxLines = 6, overflow = TextOverflow.Ellipsis,
                                color = if (testFailed) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onPrimaryContainer,
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }, text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("当前配置", style = MaterialTheme.typography.labelLarge)
                Box(Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = { profileMenu = true }, modifier = Modifier.fillMaxWidth().testTag("ai_profile_picker")) {
                        Text(editing?.name?.ifBlank { "未命名配置" } ?: "新建配置", Modifier.weight(1f),
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Icon(Icons.Outlined.ArrowDropDown, "展开配置列表")
                    }
                    DropdownMenu(profileMenu, { profileMenu = false }, modifier = Modifier.widthIn(min = 240.dp).testTag("ai_profile_menu")) {
                        profiles.forEach { profile ->
                            DropdownMenuItem(text = {
                                Text(profile.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }, trailingIcon = if (onDeleteProfile != null) {
                                {
                                    IconButton(onClick = {
                                        profileMenu = false
                                        pendingDeletion = profile
                                    }, modifier = Modifier.testTag("delete_ai_profile_${profile.id}")) {
                                        Icon(Icons.Outlined.Delete, "删除配置：${profile.name}")
                                    }
                                }
                            } else null, onClick = {
                                clearTest(); profileMenu = false; editing = profile; onSelectProfile(profile.id)
                            }, modifier = Modifier.testTag("ai_profile_${profile.id}"))
                        }
                        if (profiles.isNotEmpty()) HorizontalDivider()
                        DropdownMenuItem(text = {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Icon(Icons.Outlined.Add, null, Modifier.size(18.dp))
                                Text("新建配置")
                            }
                        }, onClick = {
                            clearTest(); profileMenu = false; editing = null; id = UUID.randomUUID().toString()
                            name = ""; apiKey = ""; rolePromptEnabled = false
                        }, modifier = Modifier.testTag("ai_profile_new"))
                    }
                }
                OutlinedTextField(name, { clearTest(); name = it }, label = { Text("配置名称") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("ai_profile_name"))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(protocol == SpeechApiProtocol.OPENAI, { clearTest(); protocol = SpeechApiProtocol.OPENAI }, { Text("OpenAI 兼容") })
                    Box {
                        FilterChip(false, { providerMenu = true }, { Text("常见供应商") }, modifier = Modifier.testTag("ai_provider_presets"))
                        DropdownMenu(providerMenu, { providerMenu = false }) {
                            AiSpeechProviderPresets.forEach { preset ->
                                DropdownMenuItem(text = { Text(preset.label) }, onClick = {
                                    clearTest(); providerMenu = false
                                    protocol = preset.protocol
                                    url = preset.url
                                    model = preset.model
                                    voice = preset.voice
                                    instructions = preset.instructions
                                    name = preset.label
                                }, modifier = Modifier.testTag("ai_provider_${preset.id}"))
                            }
                        }
                    }
                }
                Text(when (protocol) {
                    SpeechApiProtocol.MIMO -> "使用 MiMo chat/completions 接口，返回 WAV 音频。正文将发送给你配置的服务。"
                    SpeechApiProtocol.DEEPSEEK -> "使用 DeepSeek tools/tts 接口，返回 WAV 音频。正文将发送给你配置的服务。"
                    SpeechApiProtocol.GEMINI -> "使用 Gemini generateContent 接口，返回 WAV 音频。正文将发送给你配置的服务。"
                    SpeechApiProtocol.ELEVENLABS -> "使用 ElevenLabs text-to-speech/{voice_id} 接口，返回 MP3 音频。正文将发送给你配置的服务。"
                    SpeechApiProtocol.AZURE_OPENAI -> "使用 Azure OpenAI deployments 接口，返回 MP3 音频。正文将发送给你配置的服务。"
                    SpeechApiProtocol.OPENAI -> "使用 audio/speech 接口，返回 MP3 音频。正文将发送给你配置的服务。"
                }, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(url, { clearTest(); url = it }, label = { Text("服务器或完整接口地址") }, singleLine = true,
                    placeholder = { Text(when (protocol) {
                        SpeechApiProtocol.MIMO -> "https://api.xiaomimimo.com/v1"
                        SpeechApiProtocol.DEEPSEEK -> "https://api.deepseek.com/v1"
                        SpeechApiProtocol.GEMINI -> "https://generativelanguage.googleapis.com/v1beta"
                        SpeechApiProtocol.ELEVENLABS -> "https://api.elevenlabs.io/v1"
                        SpeechApiProtocol.AZURE_OPENAI -> "https://资源.openai.azure.com/?api-version=2025-03-01-preview"
                        SpeechApiProtocol.OPENAI -> "https://服务器/v1"
                    }) }, modifier = Modifier.fillMaxWidth().testTag("ai_speech_url"))
                OutlinedTextField(apiKey, { clearTest(); apiKey = it }, label = { Text("API 密钥") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().testTag("ai_speech_key"),
                    supportingText = { Text(if (savedKeyAvailable) "已保存密钥，留空沿用此服务的密钥"
                        else if (draft?.requiresApiKey == true) "此服务没有可沿用的已保存密钥，请填写 API 密钥"
                        else "没有可沿用的已保存密钥；无需密钥的服务可留空") })
                if (protocol != SpeechApiProtocol.DEEPSEEK) OutlinedTextField(model, { clearTest(); model = it }, label = { Text("模型") },
                    singleLine = true, modifier = Modifier.fillMaxWidth().testTag("ai_speech_model"))
                if (!voiceDesign) OutlinedTextField(voice, { clearTest(); voice = it }, label = { Text(when (protocol) {
                    SpeechApiProtocol.MIMO -> "预置声音（留空使用 mimo_default）"
                    SpeechApiProtocol.DEEPSEEK -> "声音 ID（默认 stella）"
                    SpeechApiProtocol.ELEVENLABS -> "声音 ID（必填）"
                    SpeechApiProtocol.GEMINI -> "预置声音"
                    SpeechApiProtocol.AZURE_OPENAI, SpeechApiProtocol.OPENAI -> "声音"
                }) },
                    supportingText = { when (protocol) {
                        SpeechApiProtocol.MIMO -> Text("例如：mimo_default、冰糖、茉莉；旧配置留空时自动使用 mimo_default")
                        SpeechApiProtocol.DEEPSEEK -> Text("可填写 stella、tide；留空使用 stella，格式固定为 WAV")
                        SpeechApiProtocol.ELEVENLABS -> Text("填写 ElevenLabs 的 Voice ID，用于拼接 text-to-speech/{voice_id} 地址")
                        SpeechApiProtocol.GEMINI -> Text("例如：Kore、Aoede；写入 prebuiltVoiceConfig.voiceName")
                        SpeechApiProtocol.AZURE_OPENAI -> Text("填写 Azure 部署对应的 OpenAI 声音名称")
                        SpeechApiProtocol.OPENAI -> Unit
                    } }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("ai_speech_voice"))
                OutlinedTextField(instructions, { clearTest(); instructions = it }, label = { Text(if (voiceDesign) "音色描述与朗读风格（必填）" else "朗读风格提示（选填）") },
                    placeholder = { Text(if (voiceDesign) "年轻成年女声，普通话清晰，温柔自然，适合小说朗读" else "平静自然，语速舒缓；对白区分情绪") }, minLines = 3, maxLines = 5,
                    supportingText = { Text(if (voiceDesign) "描述性别、年龄、音色、语气和节奏；此模型无需填写声音 ID。"
                        else when (protocol) {
                            SpeechApiProtocol.MIMO -> "填写语气、情绪、停顿等要求，作为 user 消息发送。"
                            SpeechApiProtocol.DEEPSEEK, SpeechApiProtocol.GEMINI, SpeechApiProtocol.ELEVENLABS -> "当前供应商无独立提示词字段，此项不会发送。"
                            SpeechApiProtocol.OPENAI, SpeechApiProtocol.AZURE_OPENAI -> "填写语气、情绪、停顿等要求，作为 instructions 发送；需模型支持。"
                        }) }, modifier = Modifier.fillMaxWidth().testTag("ai_speech_instructions"))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("角色音色加入提示词", style = MaterialTheme.typography.bodyMedium)
                        Text(if (draft?.supportsRolePrompt != false) "仅加入匹配到的角色音色并暂时覆盖配置默认音色 · 尚不稳定"
                            else "当前供应商无独立角色提示词字段",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(rolePromptEnabled, { clearTest(); rolePromptEnabled = it },
                        enabled = draft?.supportsRolePrompt != false, modifier = Modifier.testTag("ai_speech_role_prompt"))
                }
                Text("绑定角色", style = MaterialTheme.typography.titleSmall)
                val assignedRoles = assignedRoleIds.mapNotNull { roleId -> voiceRoles.firstOrNull { it.role.id == roleId } }
                if (assignedRoles.isEmpty()) Text("尚未绑定角色。匹配到已绑定角色时，该角色可使用此配置朗读。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                assignedRoles.forEach { reference ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(reference.role.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(reference.ownerTitle, style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        IconButton(onClick = { assignedRoleIds = assignedRoleIds - reference.role.id },
                            modifier = Modifier.size(36.dp).testTag("ai_profile_remove_role_${reference.role.id}")) {
                            Icon(Icons.Outlined.Close, "从此配置移除角色《${reference.role.name}》")
                        }
                    }
                }
                val availableRoles = voiceRoles.filter { reference ->
                    reference.role.id !in assignedRoleIds &&
                        (reference.role.speechProfileId.isNullOrBlank() || reference.role.speechProfileId == id ||
                            profiles.none { it.id == reference.role.speechProfileId })
                }
                Box {
                    OutlinedButton(enabled = availableRoles.isNotEmpty(), onClick = { roleMenu = true },
                        modifier = Modifier.fillMaxWidth().testTag("ai_profile_add_roles")) {
                        Text(if (availableRoles.isEmpty()) "没有可添加的角色" else "添加角色（${availableRoles.size}）")
                    }
                    DropdownMenu(roleMenu, { roleMenu = false }) {
                        availableRoles.forEach { reference ->
                            DropdownMenuItem(text = {
                                Column {
                                    Text(reference.role.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(reference.ownerTitle, style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }, onClick = {
                                assignedRoleIds = assignedRoleIds + reference.role.id
                                roleMenu = false
                            }, modifier = Modifier.testTag("ai_profile_add_role_${reference.role.id}"))
                        }
                    }
                }
                val unavailable = voiceRoles.count {
                    it.role.id !in assignedRoleIds && !it.role.speechProfileId.isNullOrBlank() &&
                        it.role.speechProfileId != id && profiles.any { profile -> profile.id == it.role.speechProfileId }
                }
                Text("一个配置可绑定多个角色；已被其他配置绑定的角色不会出现在添加列表。" +
                    if (unavailable > 0) "当前有 $unavailable 个角色已配对到其他配置。" else "",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (error != null) Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                if (onTestConnection != null) {
                    OutlinedButton(enabled = draft != null && !missingKey && !testing, modifier = Modifier.fillMaxWidth().testTag("ai_speech_test"), onClick = {
                        val candidate = draft ?: return@OutlinedButton
                        val generation = ++testGeneration
                        fun safeMessage(message: String) = safeAiSpeechTestMessage(message, savedProfiles.map { it.key } + candidate.key)
                        testing = true; testResult = null
                        testJob = scope.launch {
                            try {
                                val result = onTestConnection(candidate)
                                if (generation == testGeneration) { testResult = "测试成功：${safeMessage(result)}"; testFailed = false }
                            } catch (cancelled: CancellationException) { throw cancelled
                            } catch (failure: Exception) {
                                if (generation == testGeneration) {
                                    testResult = "测试失败：${safeMessage(failure.message ?: "连接失败，请检查地址、模型和密钥")}"; testFailed = true
                                }
                            } finally { if (generation == testGeneration) { testing = false; testJob = null } }
                        }
                    }) {
                        if (testing) { CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)) }
                        Text(if (testing) "测试中…" else "测试连接")
                    }
                    Text("使用当前填写内容合成短句，不保存配置。", style = MaterialTheme.typography.bodySmall)
                    if (missingKey) Text("请先填写 API 密钥，再测试连接。", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        }, confirmButton = { TextButton(enabled = error == null, onClick = {
            val saved = AiSpeechConfig(url.trim(), apiKey.trim(), model.trim(), voice.trim(), instructions.trim(), protocol, name.trim(), id, rolePromptEnabled)
            clearTest()
            if (onSaveProfileWithRoles != null) onSaveProfileWithRoles(saved, assignedRoleIds)
            else if (onSaveProfile != null) onSaveProfile(saved) else onSave(url, apiKey, model, voice, instructions)
            showConfig = false
        }) { Text("保存并启用") } }, dismissButton = { TextButton(onClick = { clearTest(); showConfig = false }) { Text("取消") } })
    }
    pendingDeletion?.let { profile ->
        AlertDialog(onDismissRequest = { pendingDeletion = null },
            modifier = Modifier.testTag("delete_ai_profile_confirm"),
            title = { Text("删除 AI 语音配置") },
            text = { Text("将删除“${profile.name}”及其保存在本机的 API 密钥；绑定到该配置的角色会恢复为跟随当前朗读配置。删除后无法恢复。") },
            confirmButton = { TextButton(modifier = Modifier.testTag("delete_ai_profile_confirm_button"), onClick = {
                pendingDeletion = null
                onDeleteProfile?.invoke(profile.id)
                if (config?.id == profile.id || editing?.id == profile.id) showConfig = false
            }) { Text("删除") } },
            dismissButton = { TextButton(modifier = Modifier.testTag("delete_ai_profile_cancel_button"),
                onClick = { pendingDeletion = null }) { Text("取消") } })
    }
}
