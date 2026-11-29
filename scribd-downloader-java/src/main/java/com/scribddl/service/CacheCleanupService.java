package com.scribddl.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.File;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;

/**
 * Deletes generated files from the cache folder once they are older than the configured TTL
 * (24 hours by default), so downloaded documents are only kept briefly for repeat downloads.
 */
@Service
public class CacheCleanupService {
    private static final Logger log = LoggerFactory.getLogger(CacheCleanupService.class);

    private final Path cacheDir;
    private final Duration ttl;

    public CacheCleanupService(@Value("${scribd.cache.dir:cache}") String cacheDirPath,
                               @Value("${scribd.cache.ttl-hours:24}") long ttlHours) {
        this.cacheDir = Paths.get(cacheDirPath).toAbsolutePath();
        this.ttl = Duration.ofHours(Math.max(1, ttlHours));
    }

    public Duration getTtl() {
        return ttl;
    }

    /** Runs shortly after startup and then every 30 minutes. */
    @Scheduled(initialDelay = 60_000, fixedDelay = 30 * 60_000)
    public void deleteExpiredFiles() {
        File[] files = cacheDir.toFile().listFiles(File::isFile);
        if (files == null) {
            return;
        }
        long cutoff = System.currentTimeMillis() - ttl.toMillis();
        int deleted = 0;
        for (File f : files) {
            if (f.getName().startsWith(".")) {
                continue; // keep .gitkeep and similar
            }
            if (f.lastModified() < cutoff && f.delete()) {
                deleted++;
            }
        }
        if (deleted > 0) {
            log.info("Cache cleanup: deleted {} file(s) older than {} hours", deleted, ttl.toHours());
        }
    }
}
