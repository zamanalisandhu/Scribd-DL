package com.scribddl.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class MemoryGuardTest {

    @Test
    void readsCgroupV2AndIgnoresReclaimableCache(@TempDir Path root) throws Exception {
        Files.writeString(root.resolve("memory.max"), "536870912\n");
        Files.writeString(root.resolve("memory.current"), "400000000\n");
        Files.writeString(root.resolve("memory.stat"),
                "anon 200000000\nfile 190000000\nkernel 8000000\nshmem 2000000\nactive_file 120000000\ninactive_file 70000000\n");
        long[] ul = MemoryGuard.usedAndLimit(root);
        assertNotNull(ul);
        assertEquals(210_000_000L, ul[0]); // file cache (incl. Chrome's program files) is not counted
        assertEquals(536_870_912L, ul[1]);
    }

    @Test
    void readsCgroupV1(@TempDir Path root) throws Exception {
        Path v1 = Files.createDirectories(root.resolve("memory"));
        Files.writeString(v1.resolve("memory.limit_in_bytes"), "536870912");
        Files.writeString(v1.resolve("memory.usage_in_bytes"), "300000000");
        Files.writeString(v1.resolve("memory.stat"), "total_rss 150000000\ntotal_shmem 1000000\ntotal_inactive_file 100000000\n");
        long[] ul = MemoryGuard.usedAndLimit(root);
        assertEquals(151_000_000L, ul[0]);
    }

    @Test
    void noLimitMeansNoGuard(@TempDir Path root) throws Exception {
        Files.writeString(root.resolve("memory.max"), "max\n");
        Files.writeString(root.resolve("memory.current"), "400000000\n");
        assertNull(MemoryGuard.usedAndLimit(root));
        Path empty = Files.createDirectories(root.resolve("x"));
        assertNull(MemoryGuard.usedAndLimit(empty));
    }

    @Test
    void marginOn512MbHost() {
        long margin = MemoryGuard.safetyMarginBytes(512L * 1024 * 1024);
        assertEquals(64L * 1024 * 1024, margin);
    }
}
