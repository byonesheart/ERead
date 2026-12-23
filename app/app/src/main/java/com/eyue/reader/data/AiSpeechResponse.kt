package com.eyue.reader.data

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Base64

internal class EmptyMimoAudioException : IOException("MiMo 未返回有效音频")

internal object AiSpeechResponse {
    private const val MAX_AUDIO = 16 * 1024 * 1024
    private const val MAX_JSON = 24 * 1024 * 1024
    fun write(config: AiSpeechConfig, input: InputStream, target: File, checkActive: () -> Unit) {
        if (config.protocol == SpeechApiProtocol.OPENAI || config.protocol == SpeechApiProtocol.DEEPSEEK ||
            config.protocol == SpeechApiProtocol.ELEVENLABS ||
            config.protocol == SpeechApiProtocol.AZURE_OPENAI) {
            target.outputStream().use { output -> copyBounded(input, MAX_AUDIO, checkActive) { bytes, count -> output.write(bytes, 0, count) } }
            require(target.length() > 0) { "AI 语音没有返回音频" }
            return
        }
        val bytes = ByteArrayOutputStream().apply { copyBounded(input, MAX_JSON, checkActive) { bytes, count -> write(bytes, 0, count) } }.toByteArray()
        if (bytes.isEmpty()) throw EmptyMimoAudioException()
        if (config.protocol == SpeechApiProtocol.GEMINI) {
            writeGemini(bytes, target, checkActive)
            return
        }
        val response = try { JSONObject(bytes.toString(Charsets.UTF_8)) }
            catch (_: Exception) { throw IOException("MiMo 响应格式无效，请检查协议与服务器地址") }
        if (response.has("error") && !response.isNull("error")) {
            throw IOException("MiMo 语音服务返回错误，请检查模型、权限与额度")
        }
        val choices = response.optJSONArray("choices") ?: throw IOException("MiMo 响应格式无效，请检查协议与模型")
        if (choices.length() == 0) throw EmptyMimoAudioException()
        val choice = choices.optJSONObject(0) ?: throw IOException("MiMo 响应格式无效，请检查协议与模型")
        val finish = if (choice.isNull("finish_reason")) "" else choice.optString("finish_reason", "")
        if (finish.isNotBlank() && finish != "stop") {
            throw IOException(if (finish == "content_filter") "MiMo 拒绝合成这段文字（内容限制）" else "MiMo 语音生成未正常完成，请检查模型与文本")
        }
        val message = choice.optJSONObject("message") ?: throw IOException("MiMo 响应格式无效，请检查协议与模型")
        if (!message.isNull("refusal") && message.optString("refusal", "").isNotBlank()) throw IOException("MiMo 拒绝合成这段文字")
        val audioObject = message.opt("audio")
        if (audioObject == null || audioObject == JSONObject.NULL) throw EmptyMimoAudioException()
        val audioFields = audioObject as? JSONObject ?: throw IOException("MiMo 音频数据格式无效")
        val audioData = audioFields.opt("data")
        if (audioData == null || audioData == JSONObject.NULL || audioData is String && audioData.isBlank()) throw EmptyMimoAudioException()
        val encoded = audioData as? String ?: throw IOException("MiMo 音频数据格式无效")
        checkActive()
        require(encoded.length <= (MAX_AUDIO + 2) / 3 * 4) { "语音响应过大，请检查接口" }
        val audio = try { Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) { throw IOException("MiMo 音频编码无效") }
        require(audio.size in 12..MAX_AUDIO && audio.copyOfRange(0, 4).contentEquals("RIFF".toByteArray()) &&
            audio.copyOfRange(8, 12).contentEquals("WAVE".toByteArray())) { "MiMo 未返回 WAV 音频" }
        checkActive()
        target.writeBytes(audio)
    }
    private fun writeGemini(bytes: ByteArray, target: File, checkActive: () -> Unit) {
        val response = try { JSONObject(bytes.toString(Charsets.UTF_8)) }
            catch (_: Exception) { throw IOException("Gemini 响应格式无效，请检查协议与服务器地址") }
        if (response.has("error") && !response.isNull("error")) {
            throw IOException("Gemini 语音服务返回错误，请检查模型、权限与额度")
        }
        val candidates = response.optJSONArray("choices") ?: response.optJSONArray("candidates")
            ?: throw IOException("Gemini 响应格式无效，请检查协议与模型")
        if (candidates.length() == 0) throw EmptyMimoAudioException()
        val candidate = candidates.optJSONObject(0) ?: throw IOException("Gemini 响应格式无效，请检查协议与模型")
        val finish = if (candidate.isNull("finishReason")) "" else candidate.optString("finishReason", "")
        if (finish.isNotBlank() && finish != "STOP") {
            throw IOException(if (finish == "SAFETY") "Gemini 拒绝合成这段文字（内容限制）" else "Gemini 语音生成未正常完成，请检查模型与文本")
        }
        val parts = candidate.optJSONObject("content")?.optJSONArray("parts")
            ?: throw EmptyMimoAudioException()
        val inline = (0 until parts.length()).mapNotNull { parts.optJSONObject(it)?.optJSONObject("inlineData") }
            .firstOrNull { it.optString("data", "").isNotBlank() } ?: throw EmptyMimoAudioException()
        val encoded = inline.optString("data")
        val mime = inline.optString("mimeType", "")
        checkActive()
        require(encoded.length <= (MAX_AUDIO + 2) / 3 * 4) { "语音响应过大，请检查接口" }
        val audio = try { Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) { throw IOException("Gemini 音频编码无效") }
        require(audio.isNotEmpty() && audio.size <= MAX_AUDIO) { "Gemini 未返回有效音频" }
        val wav = if (audio.copyOfRange(0, minOf(4, audio.size)).contentEquals("RIFF".toByteArray()) &&
            audio.size >= 12 && audio.copyOfRange(8, 12).contentEquals("WAVE".toByteArray())) audio
        else when {
            mime.contains("pcm", ignoreCase = true) || mime.contains("L16", ignoreCase = true) -> pcmToWav(audio, mime)
            else -> throw IOException("Gemini 未返回可识别的 WAV/PCM 音频，请检查模型与响应格式")
        }
        checkActive()
        target.writeBytes(wav)
    }
    private fun pcmToWav(pcm: ByteArray, mime: String): ByteArray {
        val rate = Regex("rate=(\\d+)", RegexOption.IGNORE_CASE).find(mime)?.groupValues?.get(1)?.toIntOrNull() ?: 24_000
        val channels = if (mime.contains("stereo", ignoreCase = true)) 2 else 1
        require(rate in 8_000..192_000 && pcm.size % (channels * 2) == 0) { "Gemini PCM 音频格式无效" }
        val output = ByteArrayOutputStream(44 + pcm.size)
        val dataSize = pcm.size
        fun writeInt(value: Int) {
            output.write(value and 0xff); output.write((value ushr 8) and 0xff)
            output.write((value ushr 16) and 0xff); output.write((value ushr 24) and 0xff)
        }
        fun writeShort(value: Int) { output.write(value and 0xff); output.write((value ushr 8) and 0xff) }
        output.write("RIFF".toByteArray(Charsets.US_ASCII))
        writeInt(36 + dataSize)
        output.write("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        writeInt(16); writeShort(1); writeShort(channels); writeInt(rate)
        writeInt(rate * channels * 2); writeShort(channels * 2); writeShort(16)
        output.write("data".toByteArray(Charsets.US_ASCII))
        writeInt(dataSize)
        output.write(pcm)
        return output.toByteArray()
    }
    private fun copyBounded(input: InputStream, maximum: Int, checkActive: () -> Unit, write: (ByteArray, Int) -> Unit) {
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            checkActive()
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total <= maximum) { "语音响应过大，请检查接口" }
            write(buffer, count)
        }
    }
}
