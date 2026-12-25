package com.eyue.reader.data

import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ImportConcurrencyTest {
    @Test fun chapterWorkersShareOneProcessWideLimit() {
        val limit = ImportConcurrency.chapterParallelism
        val active = AtomicInteger()
        val maximum = AtomicInteger()
        val workers = Executors.newFixedThreadPool(limit + 4)
        val start = CountDownLatch(1)
        try {
            val tasks = List(16) {
                workers.submit {
                    start.await()
                    ImportConcurrency.withChapterSlot({}) {
                        val now = active.incrementAndGet()
                        maximum.accumulateAndGet(now) { current, next -> maxOf(current, next) }
                        Thread.sleep(40)
                        active.decrementAndGet()
                    }
                }
            }
            start.countDown()
            tasks.forEach { it.get(10, TimeUnit.SECONDS) }
            assertTrue("Expected chapter work to run", maximum.get() >= 1)
            assertTrue("Active chapter work exceeded $limit: ${maximum.get()}", maximum.get() <= limit)
        } finally {
            workers.shutdownNow()
        }
    }
}
