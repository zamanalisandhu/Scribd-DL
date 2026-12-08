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
        Files.writeString(root.resolve("memory.stat"), "anon 300000000\ninactive_file 50000000\nactive_file 1\n");
        long[] ul = MemoryGuard.usedAndLimit(root);
        assertNotNull(ul);
        assertEquals(350_000_000L, ul[0]);
        assertEquals(536_870_912L, ul[1]);
    }

    @Test
    void readsCgroupV1(@TempDir Path root) throws Exception {
        Path v1 = Files.createDirectories(root.resolve("memory"));
        Files.writeString(v1.resolve("memory.limit_in_bytes"), "536870912");
        Files.writeString(v1.resolve("memory.usage_in_bytes"), "300000000");
        Files.writeString(v1.resolve("memory.stat"), "total_inactive_file 100000000\n");
        long[] ul = MemoryGuard.usedAndLimit(root);
        assertEquals(200_000_000L, ul[0]);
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
        assertTrue(margin >= 40L * 1024 * 1024 && margin <= 48L * 1024 * 1024);
    }
}
