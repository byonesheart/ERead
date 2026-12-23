package com.eyue.reader.data

import com.eyue.reader.ui.AiSpeechChunk
import com.eyue.reader.ui.ReaderSpeechSegment
import com.eyue.reader.ui.aiSpeechChunks
import com.eyue.reader.ui.readerDialogueRanges
import java.util.IdentityHashMap
import kotlin.math.abs

internal data class PlannedAiSpeechChunk(val chunk: AiSpeechChunk, val roleInstructions: String, val roleId: String?)

/**
 * Fast, training-free speaker matching. The reader first applies its quote-pair dialogue check, then scores enabled
 * role-name regexes in a window of at most five paragraphs (including the dialogue paragraph). Only the selected role's
 * prompt is attached to the resulting chunk.
 */
internal class AiSpeechRolePlanner(private val bookId: String, bookRoles: List<BookVoiceRole>,
    commonRoles: List<BookVoiceRole> = emptyList(), private val checkActive: () -> Unit = {}) {
    var lastDialogueRoleId: String? = null
        private set
    private data class Candidate(val role: BookVoiceRole, val pattern: Regex, val priority: Int)
    private data class Sentence(val range: IntRange, val dialogue: Boolean)
    private val roles = (bookRoles.map { it to if (it.kind == VoiceRoleKind.CHARACTER) 0 else 1 } +
        commonRoles.map { it to if (it.kind == VoiceRoleKind.CHARACTER) 2 else 3 })
        .filter { it.first.enabled }.map { Candidate(it.first, Regex(it.first.nameRegex), it.second) }
    private val terminators = "。！？!?；;."

    private fun prompt(role: BookVoiceRole?) = role?.let {
        val voiceRule = if (it.voice.isNotBlank()) {
            "本段只使用以下音色，暂时覆盖语音配置中的默认音色：${it.voice}\n"
        } else {
            "该角色没有单独设置音色，本段沿用语音配置中的默认音色。\n"
        }
        voiceRule + "资料仅指导声音和表演，不要朗读资料本身：\n" +
            "角色：${it.name}\n名字正则：${it.nameRegex}\n角色描述：${it.description}\n角色场景：${it.scenes}"
    }.orEmpty()

    private fun paragraphRanges(text: String): List<IntRange> {
        val ranges = mutableListOf<IntRange>()
        var start = 0
        while (start < text.length) {
            val newline = text.indexOf('\n', start)
            val end = if (newline < 0) text.length else newline
            if (start < end && text.substring(start, end).isNotBlank()) ranges += start until end
            if (newline < 0) break
            start = newline + 1
        }
        return ranges
    }

    private fun sentenceRanges(text: String, paragraph: IntRange, dialogueRanges: List<IntRange>): List<Sentence> {
        val sentences = mutableListOf<IntRange>()
        var start = paragraph.first
        var cursor = start
        while (cursor <= paragraph.last) {
            val decimalPoint = text[cursor] == '.' && cursor > start && cursor < paragraph.last &&
                text[cursor - 1].isDigit() && text[cursor + 1].isDigit()
            if (text[cursor] in terminators && !decimalPoint) {
                var end = cursor + 1
                while (end <= paragraph.last && (text[end] in terminators || text[end] in "”」』\"")) end++
                sentences += start until end
                start = end
                cursor = end
            } else cursor++
        }
        if (start <= paragraph.last) sentences += start until paragraph.last + 1
        return sentences.map { sentence ->
            Sentence(sentence, dialogueRanges.any { quote -> quote.first <= sentence.last && quote.last >= sentence.first })
        }
    }

    /**
     * Character distance inside the current paragraph dominates; surrounding paragraphs decay with distance.
     * A previous dialogue speaker wins ties, then the documented book/common role priority is applied.
     */
    private fun matchedSpeaker(paragraphs: List<IntRange>, context: String, currentParagraph: Int,
        sentence: IntRange, previous: BookVoiceRole?): BookVoiceRole? {
        val scores = LinkedHashMap<Candidate, Double>()
        val sentenceCenter = (sentence.first + sentence.last) / 2
        var first = maxOf(0, currentParagraph - 2)
        var last = minOf(paragraphs.lastIndex, first + 4)
        first = maxOf(0, last - 4)
        for (paragraphIndex in first..last) {
            checkActive()
            val range = paragraphs[paragraphIndex]
            val paragraph = context.substring(range.first, range.last + 1)
            val paragraphDistance = abs(paragraphIndex - currentParagraph)
            for (candidate in roles) {
                var count = 0
                for (match in candidate.pattern.findAll(paragraph)) {
                    checkActive()
                    if (match.range.isEmpty() || count++ >= 12) continue
                    val globalCenter = range.first + (match.range.first + match.range.last) / 2
                    val contribution = if (paragraphDistance == 0) {
                        1.0 / (1.0 + abs(globalCenter - sentenceCenter).toDouble() / 24.0)
                    } else {
                        0.4 / paragraphDistance.toDouble()
                    }
                    scores[candidate] = (scores[candidate] ?: 0.0) + contribution
                }
            }
        }
        val priority = scores.keys.minOfOrNull { it.priority } ?: return null
        val ranked = scores.filterKeys { it.priority == priority }
        val best = ranked.values.maxOrNull() ?: return null
        val tied = ranked.filterValues { abs(it - best) < 1e-9 }.keys
        previous?.let { selected -> tied.firstOrNull { it.role.id == selected.id }?.let { return it.role } }
        return tied.minWithOrNull(compareBy<Candidate> { it.priority }.thenBy { it.role.id })?.role
    }

    private fun narrator(segment: ReaderSpeechSegment, paragraphStart: Int): BookVoiceRole? {
        val narrators = roles.filter { it.role.kind == VoiceRoleKind.NARRATOR }
            .let { candidates -> candidates.minOfOrNull { it.priority }?.let { level -> candidates.filter { it.priority == level } } }
            .orEmpty()
        if (narrators.isEmpty()) return null
        // Stable pseudo-random choice keeps the narration voice consistent for the same paragraph and session.
        val seed = "$bookId:${segment.chapter}:${segment.page}:$paragraphStart".hashCode()
        return narrators[(seed.toLong() and 0xffffffffL).rem(narrators.size).toInt()].role
    }

    fun plan(source: List<ReaderSpeechSegment>, seedRoleId: String? = null): Sequence<PlannedAiSpeechChunk> = sequence {
        lastDialogueRoleId = seedRoleId
        if (roles.isEmpty()) {
            aiSpeechChunks(source).forEach { yield(PlannedAiSpeechChunk(it, "", null)) }
            return@sequence
        }
        var previousDialogue = roles.firstOrNull { it.role.id == seedRoleId }?.role
        val processedThrough = IdentityHashMap<String, Int>()
        for (segment in source) {
            val context = segment.roleContext ?: segment.text
            val origin = if (segment.roleContext == null) 0 else segment.offset
            val spokenEnd = minOf(context.length, origin + segment.text.length)
            if (origin >= spokenEnd) continue
            val alreadyProcessed = processedThrough[context] ?: 0
            val scanEnd = spokenEnd
            val paragraphs = paragraphRanges(context)
            for ((paragraphIndex, paragraph) in paragraphs.withIndex()) {
                checkActive()
                if (paragraph.last < alreadyProcessed || paragraph.first >= scanEnd) continue
                val dialogueRanges = readerDialogueRanges(context, paragraph.first, paragraph.last + 1)
                val sentences = sentenceRanges(context, paragraph, dialogueRanges)
                for (sentence in sentences) {
                    if (sentence.range.last < alreadyProcessed || sentence.range.first >= scanEnd) continue
                    val selected = if (sentence.dialogue) {
                        matchedSpeaker(paragraphs, context, paragraphIndex, sentence.range, previousDialogue)
                            ?: previousDialogue ?: narrator(segment, paragraph.first)
                    } else narrator(segment, paragraph.first)
                    if (sentence.dialogue && selected != null) {
                        previousDialogue = selected
                        lastDialogueRoleId = selected.id
                    }
                    val absoluteStart = maxOf(sentence.range.first, origin, alreadyProcessed)
                    val absoluteEnd = minOf(sentence.range.last + 1, spokenEnd)
                    if (absoluteStart >= absoluteEnd) continue
                    val instructions = prompt(selected)
                    var cursor = absoluteStart
                    while (cursor < absoluteEnd) {
                        checkActive()
                        var end = minOf(absoluteEnd, cursor + 240)
                        if (end < absoluteEnd && context[end - 1].isHighSurrogate()) end--
                        if (end <= cursor) break
                        val localStart = cursor - origin
                        val localEnd = end - origin
                        if (localStart >= 0 && localEnd <= segment.text.length) {
                            val spoken = segment.text.substring(localStart, localEnd)
                            if (spoken.isNotBlank()) yield(PlannedAiSpeechChunk(
                                AiSpeechChunk(segment, localStart, localEnd, spoken), instructions, selected?.id))
                        }
                        cursor = end
                    }
                }
            }
            processedThrough[context] = maxOf(alreadyProcessed, scanEnd)
        }
    }

    /** Extract a chapter's last dialogue voice while preserving the caller's continuity seed. */
    fun seedRoleId(source: List<ReaderSpeechSegment>, initialRoleId: String? = null): String? {
        plan(source, initialRoleId).forEach { }
        return lastDialogueRoleId
    }
}
