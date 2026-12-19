package com.eyue.reader.ui

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** An exact negative test for BMP characters. Collisions only cause an extra chapter read. */
internal class ChapterSearchIndex {
    private class Entry(val length: Int, val chars: java.util.BitSet)
    private val entries = android.util.LruCache<Int, Entry>(2048)
    private val texts = object : android.util.LruCache<Int, String>(1024 * 1024) {
        override fun sizeOf(key: Int, value: String) = value.length.coerceAtLeast(1)
    }
    private val lock = Mutex()
    private fun bit(c: Char) = c.uppercaseChar().lowercaseChar().code and 8191

    fun absentLength(index: Int, needle: String): Int? {
        val entry = entries[index] ?: return null
        return entry.length.takeIf { needle.any { c -> !c.isSurrogate() && !entry.chars[bit(c)] } }
    }

    suspend fun text(index: Int, load: suspend () -> String): String = lock.withLock {
        texts[index] ?: load().also { value ->
            if (entries[index] == null) {
                val chars = java.util.BitSet(8192)
                value.forEach { chars.set(bit(it)) }
                entries.put(index, Entry(value.length, chars))
            }
            texts.put(index, value)
        }
    }
}
