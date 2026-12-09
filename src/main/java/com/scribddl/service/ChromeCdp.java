package com.scribddl.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scribddl.util.MemoryGuard;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One headless Chrome that stays running and prints pages through the DevTools protocol.
 * Starting Chrome costs ~13 s on a 0.1-CPU host (Render free), most of a 12-page chunk's time;
 * keeping one Chrome for a whole document removes that cost for every chunk after the first.
 */
final class ChromeCdp implements AutoCloseable {

    enum Outcome { OK, MEMORY_STOP, TIMEOUT, ERROR }

    record Result(Outcome outcome, String detail) {}

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Process process;
    private final Path profile;
    private final WebSocket ws;
    private final AtomicInteger ids = new AtomicInteger();
    private final Map<Integer, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private volatile boolean dead;
    volatile long lastUsedMs = System.currentTimeMillis();
    /** Prints running right now; an idle Chrome is only closed when this is 0. */
    final AtomicInteger active = new AtomicInteger();
    /** Longest wait for one DevTools step other than the print itself. */
    private static final long STEP_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(30);

    private ChromeCdp(Process process, Path profile, WebSocket ws) {
        this.process = process;
        this.profile = profile;
        this.ws = ws;
    }

    /** Starts Chrome with the given flags plus a DevTools port and connects to it. */
    static ChromeCdp start(String browserPath, List<String> flags, long startTimeoutSec) throws Exception {
        Path profile = Files.createTempDirectory("chrome_cdp_");
        List<String> cmd = new ArrayList<>();
        cmd.add(browserPath);
        cmd.addAll(flags);
        cmd.add("--user-data-dir=" + profile.toAbsolutePath());
        cmd.add("--remote-debugging-port=0");
        cmd.add("about:blank");
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("DBUS_SESSION_BUS_ADDRESS", "disabled:");
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        Process process = pb.start();
        try {
            // Chrome writes "<port>\n<browser ws path>" here once DevTools is listening.
            Path portFile = profile.resolve("DevToolsActivePort");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(startTimeoutSec);
            List<String> lines = List.of();
            while (System.nanoTime() < deadline) {
                if (!process.isAlive()) throw new IllegalStateException("Chrome exited with code " + process.exitValue());
                if (Files.exists(portFile)) {
                    lines = Files.readAllLines(portFile, StandardCharsets.UTF_8);
                    if (lines.size() >= 2) break;
                }
                Thread.sleep(100);
            }
            if (lines.size() < 2) throw new TimeoutException("Chrome DevTools did not start within " + startTimeoutSec + "s");
            URI uri = URI.create("ws://127.0.0.1:" + lines.get(0).trim() + lines.get(1).trim());
            ChromeCdp[] self = new ChromeCdp[1];
            WebSocket ws = HttpClient.newHttpClient().newWebSocketBuilder()
                    .buildAsync(uri, new Listener(() -> self[0]))
                    .get(20, TimeUnit.SECONDS);
            self[0] = new ChromeCdp(process, profile, ws);
            // Make sure the browser answers before any work is sent. (With these flags Chrome opens no
            // first tab; each print creates its own.)
            self[0].call("Browser.getVersion", obj(), null, System.nanoTime() + TimeUnit.SECONDS.toNanos(startTimeoutSec));
            return self[0];
        } catch (Exception e) {
            MemoryGuard.killTree(process);
            deleteDir(profile);
            throw e;
        }
    }

    boolean isAlive() {
        return !dead && process.isAlive();
    }

    ProcessHandle handle() {
        return process.toHandle();
    }

    /**
     * Opens the HTML file in a new tab, waits for it (and its fonts) to load, prints it and writes the
     * PDF to {@code out}. While waiting, the container's memory is watched: near the limit Chrome is
     * killed (MEMORY_STOP) so the server itself is not restarted.
     */
    Result print(String fileUrl, File out, long timeoutSec) {
        active.incrementAndGet();
        lastUsedMs = System.currentTimeMillis();
        String step = "start";
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec);
        String targetId = null;
        try {
            step = "open tab";
            // On a freshly started Chrome the first new tab can vanish right away ("No target with given
            // id found"): open another one, a few times if needed.
            String session = null;
            for (int attempt = 1; session == null; attempt++) {
                targetId = call("Target.createTarget", obj().put("url", "about:blank"), null, deadline).path("targetId").asText();
                try {
                    session = call("Target.attachToTarget", obj().put("targetId", targetId).put("flatten", true), null, deadline)
                            .path("sessionId").asText();
                } catch (IllegalStateException e) {
                    if (attempt >= 5 || !String.valueOf(e.getMessage()).contains("No target")) throw e;
                    targetId = null;
                    Thread.sleep(200L * attempt);
                }
            }
            step = "attach";
            call("Page.enable", obj(), session, deadline);
            step = "navigate";
            JsonNode nav = call("Page.navigate", obj().put("url", fileUrl), session, deadline);
            if (nav.hasNonNull("errorText")) throw new IllegalStateException("navigate: " + nav.get("errorText").asText());
            step = "load";
            // Wait for the load event (images included), then for web fonts.
            while (true) {
                JsonNode r = call("Runtime.evaluate", obj().put("expression", "document.readyState").put("returnByValue", true), session, deadline);
                // Until the navigation commits, the old about:blank page also says "complete".
                JsonNode v = r.path("result").path("value");
                if ("complete".equals(v.asText()) && isFileDoc(session, deadline)) break;
                Thread.sleep(150);
            }
            step = "fonts";
            call("Runtime.evaluate", obj().put("expression", "document.fonts.ready.then(() => true)")
                    .put("awaitPromise", true).put("returnByValue", true), session, deadline);
            step = "print";
            JsonNode pdf = call("Page.printToPDF", obj()
                    .put("printBackground", true)
                    .put("preferCSSPageSize", true)
                    .put("displayHeaderFooter", false)
                    .put("generateTaggedPDF", false)
                    .put("generateDocumentOutline", false)
                    .put("marginTop", 0).put("marginBottom", 0).put("marginLeft", 0).put("marginRight", 0), session, deadline);
            Files.write(out.toPath(), Base64.getDecoder().decode(pdf.path("data").asText()));
            return new Result(Outcome.OK, "");
        } catch (MemoryStop m) {
            close();
            return new Result(Outcome.MEMORY_STOP, m.getMessage());
        } catch (TimeoutException t) {
            close();
            return new Result(Outcome.TIMEOUT, "at " + step + ": " + t.getMessage());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            close();
            return new Result(Outcome.ERROR, "interrupted");
        } catch (Exception e) {
            close(); // a half-broken Chrome is restarted on the next print
            return new Result(Outcome.ERROR, "at " + step + ": " + e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            lastUsedMs = System.currentTimeMillis();
            active.decrementAndGet();
            if (targetId != null && isAlive()) {
                try { send("Target.closeTarget", obj().put("targetId", targetId), null); } catch (Exception ignored) {}
            }
        }
    }

    private boolean isFileDoc(String session, long deadline) throws Exception {
        JsonNode r = call("Runtime.evaluate", obj().put("expression", "location.protocol").put("returnByValue", true), session, deadline);
        return "file:".equals(r.path("result").path("value").asText());
    }

    private static final class MemoryStop extends Exception {
        MemoryStop(String msg) { super(msg); }
    }

    /** Sends a command and waits for its answer, checking memory every half second. */
    private JsonNode call(String method, ObjectNode params, String session, long deadline) throws Exception {
        if (!"Page.printToPDF".equals(method)) deadline = Math.min(deadline, System.nanoTime() + STEP_TIMEOUT_NS);
        CompletableFuture<JsonNode> f = send(method, params, session);
        while (true) {
            if (!isAlive()) throw new IllegalStateException("Chrome stopped");
            try {
                JsonNode msg = f.get(500, TimeUnit.MILLISECONDS);
                if (msg.has("error")) throw new IllegalStateException(method + ": " + msg.get("error"));
                return msg.path("result");
            } catch (TimeoutException ignored) {
                // still waiting
            }
            long[] ul = MemoryGuard.usedAndLimit();
            if (ul != null) {
                long chrome = MemoryGuard.treeRssBytes(process.toHandle());
                MemoryGuard.recordSample(ul[0], chrome);
                if (ul[0] > ul[1] - MemoryGuard.safetyMarginBytes(ul[1])) {
                    throw new MemoryStop("stopped at " + (ul[0] >> 20) + "/" + (ul[1] >> 20) + " MB, Chrome " + (chrome >> 20) + " MB");
                }
            }
            if (System.nanoTime() > deadline) throw new TimeoutException(method + " took too long");
        }
    }

    private CompletableFuture<JsonNode> send(String method, ObjectNode params, String session) {
        int id = ids.incrementAndGet();
        ObjectNode msg = obj().put("id", id).put("method", method);
        msg.set("params", params);
        if (session != null) msg.put("sessionId", session);
        CompletableFuture<JsonNode> f = new CompletableFuture<>();
        pending.put(id, f);
        synchronized (ws) {
            ws.sendText(msg.toString(), true).join();
        }
        return f;
    }

    private void onMessage(String text) {
        try {
            JsonNode msg = JSON.readTree(text);
            if (msg.has("id")) {
                CompletableFuture<JsonNode> f = pending.remove(msg.get("id").asInt());
                if (f != null) f.complete(msg);
            }
        } catch (Exception ignored) {}
    }

    private void onClosed() {
        dead = true;
        pending.values().forEach(f -> f.completeExceptionally(new IllegalStateException("DevTools connection closed")));
        pending.clear();
    }

    private static ObjectNode obj() {
        return JSON.createObjectNode();
    }

    @Override
    public void close() {
        dead = true;
        try { ws.abort(); } catch (Exception ignored) {}
        MemoryGuard.killTree(process);
        try { process.waitFor(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        pending.values().forEach(f -> f.completeExceptionally(new IllegalStateException("Chrome closed")));
        pending.clear();
        deleteDir(profile);
    }

    private static void deleteDir(Path dir) {
        try (var s = Files.walk(dir)) {
            s.sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
        } catch (Exception ignored) {}
    }

    /** Collects text frames (a large PDF arrives in many parts) and hands whole messages on. */
    private static final class Listener implements WebSocket.Listener {
        private final java.util.function.Supplier<ChromeCdp> owner;
        private final StringBuilder buf = new StringBuilder();

        Listener(java.util.function.Supplier<ChromeCdp> owner) {
            this.owner = owner;
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            buf.append(data);
            if (last) {
                String text = buf.toString();
                buf.setLength(0);
                ChromeCdp c = owner.get();
                if (c != null) c.onMessage(text);
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
            ChromeCdp c = owner.get();
            if (c != null) c.onClosed();
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            ChromeCdp c = owner.get();
            if (c != null) c.onClosed();
        }
    }
}
