package com.scribddl.web;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RateLimitFilterTest {

    @Test
    void usesTheAddressAddedByTheTrustedProxy() {
        // Render appends the real visitor; anything before it may be made up by the client.
        assertEquals("203.0.113.7", RateLimitFilter.clientIp("1.1.1.1, 203.0.113.7", "10.0.0.1", 1));
        assertEquals("1.1.1.1", RateLimitFilter.clientIp("1.1.1.1, 203.0.113.7", "10.0.0.1", 2));
    }

    @Test
    void ignoresTheHeaderWhenNoProxyIsTrusted() {
        assertEquals("10.0.0.1", RateLimitFilter.clientIp("1.1.1.1", "10.0.0.1", 0));
        assertEquals("10.0.0.1", RateLimitFilter.clientIp(null, "10.0.0.1", 1));
    }

    private static MockHttpServletRequest req(String path, String... params) {
        MockHttpServletRequest r = new MockHttpServletRequest("GET", path);
        for (int i = 0; i + 1 < params.length; i += 2) r.setParameter(params[i], params[i + 1]);
        return r;
    }

    @Test
    void countsEachDownloadOnce() {
        assertTrue(RateLimitFilter.isDownload(req("/api/build", "start", "1")));   // starting a build
        assertFalse(RateLimitFilter.isDownload(req("/api/build")));                // status check
        assertFalse(RateLimitFilter.isDownload(req("/api/download", "via", "build"))); // fetching the built file
        assertTrue(RateLimitFilter.isDownload(req("/api/download")));              // old one-request download
        assertFalse(RateLimitFilter.isDownload(req("/api/progress")));
    }
}
