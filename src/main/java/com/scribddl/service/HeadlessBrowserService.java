package com.scribddl.service;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import com.scribddl.util.MemoryGuard;
import com.scribddl.util.MojibakeFixer;
import org.apache.pdfbox.io.IOUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Service
public class HeadlessBrowserService {
    private static final Logger log = LoggerFactory.getLogger(HeadlessBrowserService.class);

    /** How long Chrome may take to answer --version. Small hosts (e.g. 0.1 CPU) need far more than a few seconds. */
    private static final long VERIFY_TIMEOUT_SECONDS = 45;
    /** When no browser was found, look again this often (a slow first check must not disable PDFs for good). */
    private static final long REDETECT_INTERVAL_MS = 60_000;

    private volatile String browserPath;
    private volatile long lastDetectMs;
    private volatile boolean detecting = true;
    private volatile String detectLog = "";
    private volatile String lastExecutionLog = "none";
    private final ThreadLocal<Boolean> stoppedForMemory = ThreadLocal.withInitial(() -> false);

    /** Whether this thread's last render was stopped because the server was close to its memory limit. */
    public boolean lastRenderStoppedForMemory() {
        return stoppedForMemory.get();
    }

    public String getLastExecutionLog() {
        if ("none".equals(lastExecutionLog) && !detectLog.isEmpty()) return detectLog;
        return lastExecutionLog;
    }

    public HeadlessBrowserService() {
        // Checked in the background so the server starts (and answers health checks) right away;
        // a PDF request that arrives meanwhile waits for the check to finish.
        Thread t = new Thread(this::detect, "browser-detect");
        t.setDaemon(true);
        t.start();
    }

    /** Whether a browser has been found, without waiting for or starting a check (for health checks). */
    public boolean isDetected() {
        return browserPath != null;
    }

    private synchronized void detect() {
        if (browserPath != null) return;
        detecting = true;
        lastDetectMs = System.currentTimeMillis();
        try {
            browserPath = detectBrowserExecutable();
        } finally {
            detecting = false;
        }
        if (browserPath != null) {
            detectLog = "DETECTED: " + browserPath;
            log.info("Headless browser detected and verified: {}", browserPath);
        } else {
            log.warn("No functional headless Chrome/Edge detected ({}). Will look again on the next PDF request.", detectLog);
        }
    }

    public boolean isAvailable() {
        if (browserPath == null && (detecting || System.currentTimeMillis() - lastDetectMs > REDETECT_INTERVAL_MS)) {
            detect(); // waits for a check already running, or starts a new one
        }
        return browserPath != null;
    }

    public String getBrowserPath() {
        return browserPath;
    }

    public String testBrowserVersion() {
        if (browserPath == null) return "Browser not detected";
        try {
            Process process = new ProcessBuilder(browserPath, "--version").redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = r.readLine()) != null) {
                    sb.append(line).append(" ");
                }
                process.waitFor(5, TimeUnit.SECONDS);
                return sb.toString().trim() + " (exitCode=" + process.exitValue() + ")";
            }
        } catch (Exception e) {
            return "Execution error: " + e.getMessage();
        }
    }

    /**
     * Renders the HTML to PDF with headless Chrome. If the rendered text comes out as mojibake
     * (wrong encoding), it automatically re-renders once from a pure-ASCII copy of the HTML in which
     * every non-ASCII character is a numeric character reference, so encoding detection cannot fail.
     */
    public byte[] renderHtmlToPdf(String htmlContent, String docId, int expectedPageCount) {
        stoppedForMemory.set(false);
        boolean[] mojibake = new boolean[1];
        byte[] pdf = renderOnce(htmlContent, docId, expectedPageCount, mojibake);
        if (pdf == null && mojibake[0] && !stoppedForMemory.get()) {
            log.warn("Mojibake detected in rendered PDF for doc {}; auto-retrying with ASCII-safe HTML", docId);
            mojibake[0] = false;
            pdf = renderOnce(MojibakeFixer.toAsciiSafeHtml(htmlContent), docId + "_ascii", expectedPageCount, mojibake);
            if (pdf == null && mojibake[0]) {
                log.warn("Mojibake persisted after ASCII-safe retry for doc {}; falling back to image assembly", docId);
            }
        }
        return pdf;
    }

    /** Keep one Chrome running between chunks and documents (scribd.render.persistent-chrome). Off by default:
     *  on Render (Linux, 0.1 CPU) its new tabs vanished ("Session with given id not found") and every chunk fell back. */
    @org.springframework.beans.factory.annotation.Value("${scribd.render.persistent-chrome:false}")
    private boolean persistentChrome = false;
    /** Close the running Chrome after this long without work, to give its memory back. */
    private static final long CHROME_IDLE_MS = 90_000;
    /** Start a fresh Chrome after this many prints, so memory it never gives back cannot pile up. */
    private static final int CHROME_MAX_PRINTS = 60;
    private ChromeCdp cdp;
    private int cdpPrints;

    private synchronized ChromeCdp persistentChrome(String browserPath) throws Exception {
        if (cdp != null && (!cdp.isAlive() || cdpPrints >= CHROME_MAX_PRINTS)) {
            cdp.close();
            cdp = null;
        }
        if (cdp == null) {
            long t0 = System.nanoTime();
            cdp = ChromeCdp.start(browserPath, chromeFlags(false), 90);
            cdpPrints = 0;
            log.info("Persistent Chrome started in {} ms", (System.nanoTime() - t0) / 1_000_000);
            startIdleWatcher();
        }
        cdpPrints++;
        return cdp;
    }

    private volatile boolean idleWatcherStarted;

    private void startIdleWatcher() {
        if (idleWatcherStarted) return;
        idleWatcherStarted = true;
        Thread t = new Thread(() -> {
            while (true) {
                try { Thread.sleep(15_000); } catch (InterruptedException e) { return; }
                synchronized (this) {
                    if (cdp != null && cdp.active.get() == 0 && System.currentTimeMillis() - cdp.lastUsedMs > CHROME_IDLE_MS) {
                        log.info("Closing idle persistent Chrome");
                        cdp.close();
                        cdp = null;
                    }
                }
            }
        }, "chrome-idle-watcher");
        t.setDaemon(true);
        t.start();
    }

    /** Chrome flags shared by both ways of printing. */
    private List<String> chromeFlags(boolean singleRun) {
        List<String> flags = new ArrayList<>(Arrays.asList(
                "--headless=new",
                "--no-sandbox",
                "--disable-setuid-sandbox",
                "--disable-dev-shm-usage",
                "--disable-gpu",
                "--disable-software-rasterizer",
                "--disable-extensions",
                "--disable-default-apps",
                "--disable-sync",
                "--disable-translate",
                "--disable-background-networking",
                "--disable-domain-reliability",
                "--disable-component-update",
                "--disable-speech-api",
                "--disable-accelerated-2d-canvas",
                "--in-process-gpu",
                "--dbus-stub",
                "--renderer-process-limit=1",
                "--js-flags=--max-old-space-size=96",
                "--disk-cache-size=1",
                "--media-cache-size=1",
                "--disable-features=AudioServiceOutOfProcess,IsolateOrigins,site-per-process,MediaRouter",
                "--metrics-recording-only",
                "--no-first-run",
                "--disable-web-security",
                "--allow-running-insecure-content",
                "--allow-file-access-from-files",
                "--no-pdf-header-footer",
                // Chrome tags every text span for accessibility by default: ~1,700 structure objects per
                // page, which made a 478-page book 112 MB instead of ~10 MB and slowed merge + branding.
                "--disable-pdf-tagging"));
        // One renderer for everything keeps memory low on a small host; bigger hosts print several
        // chunks at once in the same persistent Chrome and need a renderer each.
        if (!singleRun && ScribdService.machineMemoryBytes() >= 1_500L * 1024 * 1024) {
            flags.remove("--renderer-process-limit=1");
        }
        return flags;
    }

    private byte[] renderOnce(String htmlContent, String docId, int expectedPageCount, boolean[] mojibakeDetected) {
        if (!isAvailable()) {
            return null;
        }
        String browserPath = this.browserPath;

        Path tempHtml = null;
        Path tempPdf = null;
        Path tempProfile = null;
        try {
            tempHtml = Files.createTempFile("scribd_" + docId + "_", ".html");
            tempPdf = Files.createTempFile("scribd_" + docId + "_raw_", ".pdf");
            tempProfile = Files.createTempDirectory("chrome_profile_");

            // Leading BOM forces Chrome to decode as UTF-8 even when the page has no <meta charset>;
            // without it Chrome may sniff windows-1252 and turn non-Latin text (e.g. Hindi) into mojibake.
            Files.writeString(tempHtml, "﻿" + htmlContent, StandardCharsets.UTF_8);
            String debugDir = System.getProperty("scribd.debug.htmlDir");
            if (debugDir != null && !debugDir.isBlank()) {
                Files.createDirectories(Path.of(debugDir));
                Files.writeString(Path.of(debugDir, docId + ".html"), htmlContent, StandardCharsets.UTF_8);
            }

            String fileUrl = tempHtml.toUri().toString();

            // Cloud bounded timeout: minimum 90s, up to 120s
            long timeoutSeconds = Math.min(120, Math.max(90, (long) (expectedPageCount * 3.0)));

            StringBuilder logOutput = new StringBuilder();
            boolean printed = false;
            if (persistentChrome) {
                // Fast path: one Chrome that stays running (no ~13 s start-up per chunk on a slow host).
                ChromeCdp cdp = null;
                try {
                    cdp = persistentChrome(browserPath);
                } catch (Exception e) {
                    log.warn("Persistent Chrome could not start ({}); printing with a new Chrome", e.getMessage());
                }
                if (cdp != null) {
                    ChromeCdp.Result r = cdp.print(fileUrl, tempPdf.toFile(), timeoutSeconds);
                    switch (r.outcome()) {
                        case OK -> printed = true;
                        case MEMORY_STOP -> {
                            lastExecutionLog = "MEMORY_STOP: Doc " + docId + " (" + expectedPageCount + " pages) " + r.detail();
                            MemoryGuard.recordStop(lastExecutionLog);
                            stoppedForMemory.set(true);
                            log.warn(lastExecutionLog);
                            return null;
                        }
                        case TIMEOUT -> {
                            lastExecutionLog = "TIMEOUT: Doc " + docId + " timed out after " + timeoutSeconds + "s (" + r.detail() + ")";
                            log.warn(lastExecutionLog);
                            return null;
                        }
                        case ERROR -> log.warn("Persistent Chrome failed for doc {} ({}); printing with a new Chrome", docId, r.detail());
                    }
                }
            }
            if (!printed) {
                List<String> command = new ArrayList<>();
                command.add(browserPath);
                command.addAll(chromeFlags(true));
                command.add("--user-data-dir=" + tempProfile.toAbsolutePath());
                command.add("--print-to-pdf=" + tempPdf.toAbsolutePath());
                command.add(fileUrl);

                ProcessBuilder pb = new ProcessBuilder(command);
                pb.environment().put("DBUS_SESSION_BUS_ADDRESS", "disabled:");
                pb.redirectErrorStream(true);
                Process process = pb.start();

                // Asynchronously drain stdout/stderr so the OS pipe buffer never blocks the process
                Thread drainThread = new Thread(() -> {
                    try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            if (logOutput.length() < 8000) {
                                logOutput.append(line).append("\n");
                            }
                        }
                    } catch (Exception ignored) {}
                });
                drainThread.setDaemon(true);
                drainThread.start();

                // Wait for Chrome, and stop it early when the container gets close to its memory limit:
                // on a small host going over the limit restarts the whole server, so only Chrome is stopped
                // and the caller prints this part again in smaller pieces.
                boolean finished = false;
                int ticks = 0;
                long chrome = 0;
                boolean memoryStop = false;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
                try {
                    while (true) {
                        if (process.waitFor(500, TimeUnit.MILLISECONDS)) { finished = true; break; }
                        if (System.nanoTime() > deadline) break;
                        long[] ul = MemoryGuard.usedAndLimit();
                        if (ul != null) {
                            if (ticks++ % 10 == 0) chrome = MemoryGuard.treeRssBytes(process.toHandle()); // heavier read: every few seconds
                            MemoryGuard.recordSample(ul[0], chrome);
                            if (ul[0] > ul[1] - MemoryGuard.safetyMarginBytes(ul[1])) {
                                memoryStop = true;
                                lastExecutionLog = "MEMORY_STOP: Doc " + docId + " (" + expectedPageCount + " pages) stopped at "
                                        + (ul[0] >> 20) + "/" + (ul[1] >> 20) + " MB, Chrome " + (chrome >> 20) + " MB";
                                break;
                            }
                        }
                    }
                } catch (InterruptedException ie) {
                    // The download was cancelled (e.g. another chunk failed): never leave Chrome running.
                    MemoryGuard.killTree(process);
                    Thread.currentThread().interrupt();
                    return null;
                }
                if (memoryStop) {
                    MemoryGuard.killTree(process);
                    MemoryGuard.recordStop(lastExecutionLog);
                    stoppedForMemory.set(true);
                    log.warn(lastExecutionLog);
                    return null;
                }
                if (!finished) {
                    MemoryGuard.killTree(process);
                    lastExecutionLog = "TIMEOUT: Doc " + docId + " timed out after " + timeoutSeconds + "s. Chrome logs: " + logOutput;
                    log.warn(lastExecutionLog);
                    return null;
                }
                drainThread.join(1000);

                int exitCode = process.exitValue();
                if (exitCode != 0) {
                    lastExecutionLog = "ERROR_EXIT: Doc " + docId + " exited with code " + exitCode + ". Chrome logs: " + logOutput;
                    log.warn(lastExecutionLog);
                    return null;
                }

            }

            File pdfFile = tempPdf.toFile();
            if (pdfFile.exists() && pdfFile.length() > 1000) {
                try (PDDocument doc = Loader.loadPDF(pdfFile, IOUtils.createTempFileOnlyStreamCache())) {
                    int actualPages = doc.getNumberOfPages();

                    // Validation: Page Count
                    if (expectedPageCount > 3 && actualPages < (expectedPageCount * 0.7)) {
                        lastExecutionLog = "PAGE_COUNT_MISMATCH: Doc " + docId + " rendered " + actualPages + "/" + expectedPageCount + " pages. Chrome logs: " + logOutput;
                        log.info(lastExecutionLog);
                        return null;
                    }

                    // Validation: Non-blank verification
                    // Ensure that document actually has rendered content (text or images)
                    PDFTextStripper textStripper = new PDFTextStripper();
                    String fullText = textStripper.getText(doc).trim();

                    boolean hasContent = !fullText.isEmpty();
                    if (!hasContent) {
                        for (PDPage p : doc.getPages()) {
                            if (p.getResources() != null && p.getResources().getXObjectNames() != null) {
                                hasContent = true;
                                break;
                            }
                        }
                    }

                    if (!hasContent) {
                        lastExecutionLog = "BLANK_PDF: Doc " + docId + " rendered blank PDF without text or images. Chrome logs: " + logOutput;
                        log.warn(lastExecutionLog);
                        return null;
                    }

                    // Validation: encoding. Garbled text means Chrome decoded the page with the wrong charset.
                    if (MojibakeFixer.looksLikeMojibake(fullText)) {
                        mojibakeDetected[0] = true;
                        lastExecutionLog = "MOJIBAKE: Doc " + docId + " rendered garbled text (ratio="
                                + String.format("%.2f", MojibakeFixer.mojibakeRatio(fullText)) + ")";
                        log.warn(lastExecutionLog);
                        return null;
                    }

                    lastExecutionLog = "SUCCESS: Doc " + docId + " rendered " + actualPages + " pages, size " + pdfFile.length() + " bytes, textLen=" + fullText.length();
                    log.info(lastExecutionLog);

                    // Safety net for Chrome builds that ignore --disable-pdf-tagging: drop the structure tree.
                    if (stripStructureTree(doc)) {
                        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                        doc.save(bos);
                        return bos.toByteArray();
                    }
                }
                return Files.readAllBytes(tempPdf);
            } else {
                lastExecutionLog = "NO_PDF: Doc " + docId + " temp PDF file missing or <1000 bytes. Chrome logs: " + logOutput;
                return null;
            }
        } catch (Exception e) {
            lastExecutionLog = "EXCEPTION: Doc " + docId + " failed with " + e.getClass().getName() + ": " + e.getMessage();
            log.error(lastExecutionLog, e);
        } finally {
            if (tempHtml != null) {
                try { Files.deleteIfExists(tempHtml); } catch (IOException ignored) {}
            }
            if (tempPdf != null) {
                try { Files.deleteIfExists(tempPdf); } catch (IOException ignored) {}
            }
            if (tempProfile != null) {
                try (var s = Files.walk(tempProfile)) {
                    s.sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
                } catch (Exception ignored) {}
            }
        }
        return null;
    }

    /** Removes the tagged-PDF structure tree (if any). Returns true when something was removed. */
    static boolean stripStructureTree(PDDocument doc) {
        org.apache.pdfbox.cos.COSDictionary catalog = doc.getDocumentCatalog().getCOSObject();
        if (!catalog.containsKey(org.apache.pdfbox.cos.COSName.STRUCT_TREE_ROOT)) return false;
        catalog.removeItem(org.apache.pdfbox.cos.COSName.STRUCT_TREE_ROOT);
        catalog.removeItem(org.apache.pdfbox.cos.COSName.MARK_INFO);
        for (PDPage page : doc.getPages()) {
            page.getCOSObject().removeItem(org.apache.pdfbox.cos.COSName.STRUCT_PARENTS);
        }
        return true;
    }

    private String detectBrowserExecutable() {
        List<String> candidates = Arrays.asList(
                // Linux / Docker - prioritize official Google Chrome Stable
                "/usr/bin/google-chrome-stable",
                "/usr/bin/google-chrome",
                "/usr/bin/chromium",
                "/usr/bin/chromium-browser",
                // Windows
                "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe",
                "C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe",
                "C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe",
                "C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe"
        );

        for (String c : candidates) {
            File f = new File(c);
            if (f.exists() && f.canExecute()) {
                if (verifyBinary(c)) {
                    return c;
                }
            }
        }

        for (String name : Arrays.asList("google-chrome-stable", "google-chrome", "chromium", "chromium-browser", "chrome", "msedge", "chrome.exe", "msedge.exe")) {
            String path = findInPath(name);
            if (path != null && verifyBinary(path)) {
                return path;
            }
        }
        if (detectLog.isEmpty()) detectLog = "NOT_FOUND: no Chrome, Chromium or Edge executable found";
        return null;
    }

    private boolean verifyBinary(String binaryPath) {
        try {
            Process process = new ProcessBuilder(binaryPath, "--version").redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            Thread drain = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (out.length() < 1000) out.append(line).append(' ');
                    }
                } catch (Exception ignored) {}
            });
            drain.setDaemon(true);
            drain.start();
            boolean finished = process.waitFor(VERIFY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                // The binary exists and started; a very slow machine is not a reason to give up on PDFs.
                process.destroyForcibly();
                detectLog = "SLOW_VERIFY: " + binaryPath + " did not answer --version within " + VERIFY_TIMEOUT_SECONDS + "s; using it anyway";
                log.warn(detectLog);
                return true;
            }
            drain.join(1000);
            if (process.exitValue() == 0) {
                return true;
            }
            detectLog = "VERIFY_FAILED: " + binaryPath + " exited with code " + process.exitValue() + ": " + out.toString().trim();
            log.warn(detectLog);
            return false;
        } catch (Exception e) {
            detectLog = "VERIFY_EXCEPTION: " + binaryPath + ": " + e.getMessage();
            log.warn(detectLog);
            return false;
        }
    }

    private String findInPath(String binaryName) {
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null) return null;
        String[] dirs = pathEnv.split(File.pathSeparator);
        for (String dir : dirs) {
            File f = new File(dir, binaryName);
            if (f.exists() && f.canExecute()) {
                return f.getAbsolutePath();
            }
        }
        return null;
    }
}
