package com.scribddl.service;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Iterator;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntConsumer;

/**
 * Limits how many documents are built at the same time, so a burst of users cannot run the
 * server out of memory (each build runs headless Chrome). Extra requests wait in a first-come,
 * first-served line and see their place in it. Requests for the same document and format are
 * serialized, so the second one reuses the file the first one built.
 */
@Component
public class DownloadQueue {
    private static final Logger log = LoggerFactory.getLogger(DownloadQueue.class);

    /** Marker the frontend looks for to show a "server is busy" message. */
    public static final String SERVER_BUSY = "SERVER_BUSY";

    public static class BusyException extends RuntimeException {
        public BusyException(String message) {
            super(message);
        }
    }

    /** Builds running at once; 0 = pick from machine memory. */
    @Value("${scribd.download.max-concurrent:0}")
    private int configuredMaxConcurrent;

    /** Requests allowed to wait in line; more are turned away with SERVER_BUSY. */
    @Value("${scribd.download.max-waiting:20}")
    private int maxWaiting;

    /** Longest a request waits for its turn before giving up. */
    @Value("${scribd.download.max-wait-seconds:900}")
    private long maxWaitSeconds;

    private int maxConcurrent;
    private Semaphore permits;
    private final ConcurrentLinkedDeque<Object> line = new ConcurrentLinkedDeque<>();
    private final ReentrantLock[] docLocks = new ReentrantLock[64];

    @PostConstruct
    void init() {
        maxConcurrent = configuredMaxConcurrent > 0 ? configuredMaxConcurrent : autoMaxConcurrent(ScribdService.machineMemoryBytes());
        permits = new Semaphore(maxConcurrent, true);
        for (int i = 0; i < docLocks.length; i++) docLocks[i] = new ReentrantLock(true);
        log.info("Download queue: {} build(s) at a time, up to {} waiting", maxConcurrent, maxWaiting);
    }

    /** 512 MB-1.5 GB servers (e.g. Render free) build one document at a time; bigger machines a few. */
    static int autoMaxConcurrent(long memoryBytes) {
        long gb = 1024L * 1024 * 1024;
        if (memoryBytes < gb * 3 / 2) return 1;
        if (memoryBytes < 6 * gb) return 2;
        return 3;
    }

    public int maxConcurrent() {
        return maxConcurrent;
    }

    public int waiting() {
        return line.size();
    }

    /** True when nobody is waiting and a build slot is free right now. */
    public boolean idle() {
        return line.isEmpty() && permits.availablePermits() > 0;
    }

    /**
     * Runs {@code work} once it is this request's turn.
     *
     * @param key       document + format; requests with the same key never run at the same time
     * @param cheap     true when the result is already built (served from cache): skips the line
     * @param onWaiting called with the number of requests ahead while waiting
     */
    public <T> T run(String key, boolean cheap, IntConsumer onWaiting, Callable<T> work) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(maxWaitSeconds);
        ReentrantLock docLock = docLocks[Math.floorMod(key.hashCode(), docLocks.length)];
        if (!docLock.tryLock(maxWaitSeconds, TimeUnit.SECONDS)) {
            throw new BusyException("This document is still being prepared for someone else. Please try again in a few minutes.");
        }
        try {
            if (cheap) {
                return work.call();
            }
            acquireTurn(onWaiting, deadline);
            try {
                return work.call();
            } finally {
                permits.release();
            }
        } finally {
            docLock.unlock();
        }
    }

    /** First-come, first-served: only the request at the head of the line may take a free slot. */
    private void acquireTurn(IntConsumer onWaiting, long deadline) throws InterruptedException {
        if (line.isEmpty() && permits.tryAcquire()) {
            return;
        }
        if (line.size() >= maxWaiting) {
            throw new BusyException("Too many downloads are waiting right now. Please try again in a few minutes.");
        }
        Object ticket = new Object();
        line.addLast(ticket);
        try {
            int lastReported = -1;
            while (true) {
                int ahead = positionOf(ticket);
                if (ahead == 0 && permits.tryAcquire(1, TimeUnit.SECONDS)) {
                    return;
                }
                if (ahead != lastReported) {
                    onWaiting.accept(ahead);
                    lastReported = ahead;
                }
                if (System.nanoTime() > deadline) {
                    throw new BusyException("The server is busy with other downloads. Please try again in a few minutes.");
                }
                if (ahead > 0) {
                    Thread.sleep(1000);
                }
            }
        } finally {
            line.remove(ticket);
        }
    }

    private int positionOf(Object ticket) {
        int i = 0;
        for (Iterator<Object> it = line.iterator(); it.hasNext(); i++) {
            if (it.next() == ticket) return i;
        }
        return 0;
    }
}
