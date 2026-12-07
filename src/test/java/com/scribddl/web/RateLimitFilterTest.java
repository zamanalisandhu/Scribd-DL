package com.scribddl.web;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
}
