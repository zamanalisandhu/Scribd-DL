package com.scribddl.service;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class DownloadQueueTest {

    private static DownloadQueue queue(int maxConcurrent, int maxWaiting) {
        DownloadQueue q = new DownloadQueue();
        ReflectionTestUtils.setField(q, "configuredMaxConcurrent", maxConcurrent);
        ReflectionTestUtils.setField(q, "maxWaiting", maxWaiting);
        ReflectionTestUtils.setField(q, "maxWaitSeconds", 30L);
        q.init();
        return q;
    }

    @Test
    void autoLimitFollowsMemory() {
        long mb = 1024L * 1024;
        assertEquals(1, DownloadQueue.autoMaxConcurrent(512 * mb));
        assertEquals(2, DownloadQueue.autoMaxConcurrent(4096 * mb));
        assertEquals(3, DownloadQueue.autoMaxConcurrent(16384 * mb));
    }

    @Test
    void neverRunsMoreThanTheLimitAndReportsPlaceInLine() throws Exception {
        DownloadQueue q = queue(1, 10);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger maxSeen = new AtomicInteger();
        List<Integer> positions = new CopyOnWriteArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(3);
        List<Future<String>> results = new java.util.ArrayList<>();
        for (int i = 0; i < 3; i++) {
            String key = "doc" + i;
            results.add(pool.submit(() -> q.run(key, false, positions::add, () -> {
                maxSeen.accumulateAndGet(running.incrementAndGet(), Math::max);
                Thread.sleep(400);
                running.decrementAndGet();
                return key;
            })));
        }
        for (Future<String> f : results) assertNotNull(f.get(20, TimeUnit.SECONDS));
        pool.shutdown();
        assertEquals(1, maxSeen.get());
        assertFalse(positions.isEmpty(), "waiting requests should be told their place in line");
    }

    @Test
    void fullLineIsTurnedAway() throws Exception {
        DownloadQueue q = queue(1, 0);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Future<?> first = pool.submit(() -> q.run("a", false, n -> {}, () -> {
            started.countDown();
            release.await();
            return null;
        }));
        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertThrows(DownloadQueue.BusyException.class, () -> q.run("b", false, n -> {}, () -> null));
        // a file that is already built skips the line
        assertEquals("cached", q.run("c", true, n -> {}, () -> "cached"));
        release.countDown();
        first.get(5, TimeUnit.SECONDS);
        pool.shutdown();
    }
}
