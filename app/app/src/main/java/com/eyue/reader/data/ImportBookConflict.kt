package com.eyue.reader.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

data class ImportBookConflict(val incoming: Book, val existing: List<Book>)

internal fun importBookCandidates(books: List<Book>, incoming: Book): List<Book> = books.filter { book ->
    book.id != incoming.id && (book.mode == incoming.mode && book.title.trim().equals(incoming.title.trim(), ignoreCase = true) ||
        !book.sourceFileName.isNullOrBlank() && book.sourceFileName == incoming.sourceFileName)
}

/**
 * Batch-scoped identity index. Old entries without an original name are hydrated once instead of
 * querying the document provider again for every imported file.
 */
internal class ImportBookLookup(private val context: Context, initial: List<Book>) {
    private val books = LinkedHashMap<String, Book>()
    private val order = HashMap<String, Int>()
    private val byTitle = HashMap<String, MutableSet<String>>()
    private val byName = HashMap<String, MutableSet<String>>()
    private val hydrated = HashSet<String>()
    private var nextOrder = 0

    init {
        initial.forEach { book ->
            order[book.id] = nextOrder++
            addIndex(book)
        }
    }

    suspend fun candidates(incoming: Book): List<Book> {
        val needsIdentity = books.values.filter { book ->
            book.id !in hydrated && (book.sourceFileName == null ||
                incoming.sourceFileName != null && book.sourceFileName == incoming.sourceFileName)
        }
        if (needsIdentity.isNotEmpty()) withContext(Dispatchers.IO) {
            needsIdentity.forEach { original ->
                val identified = hydrateBookSourceIdentity(context, original)
                replaceIndex(original, identified)
                hydrated += identified.id
            }
        }
        val ids = LinkedHashSet<String>()
        ids += byTitle[titleKey(incoming)].orEmpty()
        incoming.sourceFileName?.takeIf(String::isNotBlank)?.let { name ->
            ids += byName[name].orEmpty()
        }
        return ids.mapNotNull(books::get).sortedBy { order[it.id] ?: Int.MAX_VALUE }
    }

    /** Adds an accepted copy before it is committed, so duplicates inside one batch are detected. */
    fun add(book: Book) {
        if (book.id !in books) order[book.id] = nextOrder++
        books[book.id]?.let { removeIndex(it) }
        books[book.id] = book
        hydrated += book.id
        addIndex(book)
    }

    private fun replaceIndex(original: Book, identified: Book) {
        if (original == identified) return
        removeIndex(original)
        books[identified.id] = identified
        addIndex(identified)
    }

    private fun addIndex(book: Book) {
        books[book.id] = book
        byTitle.getOrPut(titleKey(book)) { LinkedHashSet() } += book.id
        book.sourceFileName?.takeIf(String::isNotBlank)?.let { name ->
            byName.getOrPut(name) { LinkedHashSet() } += book.id
        }
    }

    private fun removeIndex(book: Book) {
        byTitle[titleKey(book)]?.let { ids ->
            ids -= book.id
            if (ids.isEmpty()) byTitle.remove(titleKey(book))
        }
        book.sourceFileName?.takeIf(String::isNotBlank)?.let { name ->
            byName[name]?.let { ids ->
                ids -= book.id
                if (ids.isEmpty()) byName.remove(name)
            }
        }
    }

    private fun titleKey(book: Book): String =
        "${book.mode.name}\u0000${book.title.trim().lowercase(Locale.ROOT)}"
}
