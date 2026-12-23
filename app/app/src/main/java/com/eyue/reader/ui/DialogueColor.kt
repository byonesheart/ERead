package com.eyue.reader.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle

private val dialogueClosers = mapOf('“' to '”', '「' to '」', '『' to '』', '﹁' to '﹂', '﹃' to '﹄', '"' to '"')

/** The reader's quote-pair rule. Speech role matching uses this same check before selecting a voice. */
internal fun readerDialogueRanges(text: String, start: Int = 0, end: Int = text.length): List<IntRange> {
    if (start >= end || start < 0 || end > text.length) return emptyList()
    val ranges = mutableListOf<IntRange>()
    val paragraphStart = if (start == 0) 0 else text.lastIndexOf('\n', start - 1) + 1
    val paragraphEnd = text.indexOf('\n', end).takeIf { it >= 0 } ?: text.length
    val quotes = ArrayDeque<Pair<Char, Int>>()
    for (index in paragraphStart until paragraphEnd) {
        val char = text[index]
        if (char == '\n' || char == '\r') quotes.clear()
        else if (quotes.lastOrNull()?.first == char) {
            val opening = quotes.removeLast().second
            if (index > opening + 1) ranges += opening until index + 1
        } else dialogueClosers[char]?.let { quotes.addLast(it to index) }
    }
    return ranges
}

internal fun AnnotatedString.Builder.colorDialogue(text: String, start: Int, end: Int, color: Long) {
    val style = SpanStyle(color = Color(color))
    for (range in readerDialogueRanges(text, start, end)) {
        val from = maxOf(start, range.first)
        val to = minOf(end, range.last + 1)
        if (from < to) addStyle(style, from - start, to - start)
    }
}
