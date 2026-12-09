package com.scribddl.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-IP request limits, so one visitor or bot cannot keep the server busy or get it blocked by
 * Scribd. Document lookups and downloads have separate limits; progress polling and health checks
 * are not limited. Over the limit the API answers 429 with "RATE_LIMITED", which the frontend shows
 * as a friendly message.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    public static final String RATE_LIMITED = "RATE_LIMITED";

    @Value("${scribd.ratelimit.enabled:true}")
    private boolean enabled;

    @Value("${scribd.ratelimit.info-per-minute:20}")
    private int infoPerMinute;

    @Value("${scribd.ratelimit.downloads-per-10min:8}")
    private int downloadsPer10Min;

    @Value("${scribd.ratelimit.trusted-proxy-hops:1}")
    private int trustedProxyHops;

    private record Window(long startMs, int count) {}

    private final Map<String, Window> windows = new ConcurrentHashMap<>();
    private volatile long lastSweepMs = System.currentTimeMillis();

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!enabled || "OPTIONS".equalsIgnoreCase(request.getMethod())) return true;
        return !(isLookup(request) || isDownload(request));
    }

    private static boolean isLookup(HttpServletRequest request) {
        return request.getRequestURI().startsWith("/api/scribd");
    }

    /**
     * Counted as a download: starting a build (/api/build?start=1), or a download that builds the file
     * itself. Status checks (/api/build without start) and fetching a file the build already made
     * (/api/download?via=build, refused unless the file is ready) are not counted, so one download
     * is counted once.
     */
    static boolean isDownload(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path.startsWith("/api/build")) return "1".equals(request.getParameter("start"));
        if (path.startsWith("/api/download")) return !"build".equals(request.getParameter("via"));
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        boolean download = !isLookup(request);
        int limit = download ? downloadsPer10Min : infoPerMinute;
        long windowMs = download ? 10 * 60_000L : 60_000L;
        String key = (download ? "d|" : "i|") + clientIp(request.getHeader("X-Forwarded-For"), request.getRemoteAddr(), trustedProxyHops);

        long now = System.currentTimeMillis();
        sweep(now);
        Window w = windows.compute(key, (k, old) ->
                (old == null || now - old.startMs() >= windowMs) ? new Window(now, 1) : new Window(old.startMs(), old.count() + 1));

        if (w.count() > limit) {
            long retryAfterSec = Math.max(1, (w.startMs() + windowMs - now) / 1000);
            response.setStatus(429);
            response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSec));
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            String msg = RATE_LIMITED + ": too many requests, please try again in " + retryAfterSec + " seconds";
            if (download) {
                response.setContentType("text/plain");
                response.getWriter().write(msg);
            } else {
                response.setContentType("application/json");
                response.getWriter().write("{\"success\":false,\"error\":\"" + msg + "\"}");
            }
            return;
        }
        chain.doFilter(request, response);
    }

    /**
     * The visitor's IP. Each trusted proxy appends the address it received the request from to
     * X-Forwarded-For, so the entry added by the outermost trusted proxy is the real visitor; entries
     * before it may have been made up by the client.
     */
    static String clientIp(String forwardedFor, String remoteAddr, int trustedHops) {
        if (trustedHops <= 0 || forwardedFor == null || forwardedFor.isBlank()) return remoteAddr;
        String[] parts = forwardedFor.split(",");
        String ip = parts[Math.max(0, parts.length - trustedHops)].trim();
        return ip.isEmpty() ? remoteAddr : ip;
    }

    /** Drops finished windows now and then so the map does not grow without bound. */
    private void sweep(long now) {
        if (now - lastSweepMs < 5 * 60_000L) return;
        lastSweepMs = now;
        windows.entrySet().removeIf(e -> now - e.getValue().startMs() >= 10 * 60_000L);
    }
}
