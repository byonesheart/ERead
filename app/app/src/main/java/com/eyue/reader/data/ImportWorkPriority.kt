package com.eyue.reader.data

import kotlinx.coroutines.CancellationException
import java.io.Closeable
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Only import checkpoints wait here; reader loads never acquire an import lock. */
internal object ImportWorkPriority {
    private val readers = AtomicInteger()
    private val busyUntil = AtomicLong()
    val reading: Boolean get() = readers.get() > 0

    fun readerSession(): Closeable {
        readers.incrementAndGet()
        return Closeable { if (readers.decrementAndGet() == 0) busyUntil.set(0) }
    }

    fun interaction() { if (reading) busyUntil.set(System.nanoTime() + 180_000_000L) }

    fun checkpoint(check: () -> Unit) {
        check()
        while (reading && System.nanoTime() < busyUntil.get()) {
            Thread.sleep(10)
            check()
        }
    }
}

/** Process-wide bounds shared by every importer, including separate bulk-file workers. */
internal object ImportConcurrency {
    const val BOOK_BATCH_SIZE = 2
    val chapterParallelism: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
    private val chapterSlots = Semaphore(chapterParallelism, true)

    fun <T> withChapterSlot(checkActive: () -> Unit, block: () -> T): T {
        checkActive()
        try {
            chapterSlots.acquire()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("导入已取消")
        }
        try {
            checkActive()
            return block()
        } finally {
            chapterSlots.release()
        }
    }
}
