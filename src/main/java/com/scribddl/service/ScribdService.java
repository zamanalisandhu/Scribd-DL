package com.scribddl.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scribddl.model.DocInfo;
import com.scribddl.model.PageItem;
import com.scribddl.model.ProgressInfo;
import com.scribddl.util.DocxWriter;
import com.scribddl.util.MojibakeFixer;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.multipdf.PDFMergerUtility;
import org.apache.pdfbox.pdfwriter.compress.CompressParameters;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.text.PDFTextStripper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

@Service
public class ScribdService {
    private static final Logger log = LoggerFactory.getLogger(ScribdService.class);
    /** Error code the frontend recognises: the server could not reach Scribd at all (not a missing document). */
    public static final String SCRIBD_UNREACHABLE = "SCRIBD_UNREACHABLE";
    /** Marker the frontend looks for: the PDF could not be built with its text, so no file is served. */
    public static final String RENDER_FAILED = "RENDER_FAILED";
    /** Marker the frontend looks for: the document has more pages than this server can turn into a PDF. */
    public static final String TOO_LARGE_FOR_PDF = "TOO_LARGE_FOR_PDF";

    /** Marker the frontend looks for: the document was blocked after a rights holder's request. */
    public static final String DOC_BLOCKED = "DOC_BLOCKED";

    /** Documents this service refuses to open (BLOCKED_DOCS): IDs or Scribd links, separated by commas or spaces. */
    private volatile Set<String> blockedDocs = Set.of();

    @Value("${scribd.blocked-docs:}")
    void setBlockedDocs(String list) {
        Set<String> ids = new HashSet<>();
        for (String entry : list.split("[,;\\s]+")) {
            String id = entry.matches("\\d+") ? entry : extractDocId(entry);
            if (id != null) ids.add(id);
            else if (!entry.isBlank()) log.warn("BLOCKED_DOCS entry is not a document ID or link: {}", entry);
        }
        blockedDocs = Set.copyOf(ids);
    }

    private void requireNotBlocked(String docId) {
        if (blockedDocs.contains(docId)) throw new IllegalStateException(DOC_BLOCKED + ": this document is blocked");
    }

    /** Most pages built as PDF; 0 = pick from machine memory, -1 = no limit. TXT and DOCX are never limited. */
    @Value("${scribd.pdf.max-pages:0}")
    private int configuredPdfMaxPages;
    private static final String DEFAULT_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HeadlessBrowserService headlessBrowserService;
    private final BrandingService brandingService;
    private final DownloadQueue downloadQueue;
    private final HttpClient httpClient;
    private final ExecutorService downloadExecutor = Executors.newFixedThreadPool(16);

    private final Map<String, DocInfo> metaCache = new ConcurrentHashMap<>();

    /** Where the time of the last PDF build went (page data, Chrome, checks), shown by /api/health. */
    private final Map<String, String> buildTimings = new java.util.LinkedHashMap<>();
    private volatile String lastBuildTimings = "none";

    @org.springframework.beans.factory.annotation.Value("${scribd.compress-images:true}")
    private boolean compressImages = true;

    /** A file build running in the background (started by /api/build). */
    private final Map<String, CompletableFuture<DownloadResult>> buildJobs = new ConcurrentHashMap<>();
    private final ExecutorService buildJobExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "build-job");
        t.setDaemon(true);
        return t;
    });

    /** state: started | running | ready | missing | failed; for failed also the error text and HTTP status. */
    public record BuildState(String state, String error, int status) {}

    /**
     * Starts building the file in the background (start = true) or reports how the build is going.
     * The browser does not hold one request open for minutes while the file is built (connections
     * with no data for that long get cut on the way); it asks here every few seconds and fetches the
     * file once it is ready. A build lost to a server restart shows as "missing", so it can be started again.
     */
    public BuildState buildStatus(String targetUrl, String format, boolean start) {
        String docId = extractDocId(targetUrl);
        if (docId == null) throw new IllegalArgumentException("Invalid Scribd document URL");
        String fmt = format.trim().toLowerCase();
        if (blockedDocs.contains(docId)) return new BuildState("failed", DOC_BLOCKED + ": this document is blocked", 451);
        String key = docId + "_" + fmt;
        CompletableFuture<DownloadResult> job = buildJobs.get(key);
        if (job != null) {
            if (!job.isDone()) return new BuildState("running", null, 200);
            buildJobs.remove(key, job);
            try {
                job.join();
                return new BuildState("ready", null, 200);
            } catch (Exception e) {
                Throwable cause = (e instanceof java.util.concurrent.CompletionException && e.getCause() != null) ? e.getCause() : e;
                String msg = String.valueOf(cause.getMessage());
                if (cause instanceof DownloadQueue.BusyException) return new BuildState("failed", DownloadQueue.SERVER_BUSY + ": " + msg, 503);
                if (msg.startsWith(TOO_LARGE_FOR_PDF)) return new BuildState("failed", msg, 422);
                return new BuildState("failed", "Document download failed: " + msg, 500);
            }
        }
        if (isFileReady(targetUrl, fmt)) return new BuildState("ready", null, 200);
        if (!start) return new BuildState("missing", null, 200);
        CompletableFuture<DownloadResult> created = new CompletableFuture<>();
        CompletableFuture<DownloadResult> existing = buildJobs.putIfAbsent(key, created);
        if (existing != null) return new BuildState("running", null, 200);
        buildJobExecutor.execute(() -> {
            try {
                created.complete(downloadDocument(targetUrl, fmt, null));
            } catch (Throwable t) {
                created.completeExceptionally(t);
            }
        });
        return new BuildState("started", null, 200);
    }

    /** Whether a finished file for this document and format is waiting in the cache. */
    public boolean isFileReady(String targetUrl, String format) {
        String docId = extractDocId(targetUrl);
        return docId != null && cachedFileFor(docId, format.trim().toLowerCase()).length() > 1000;
    }

    /** Persistent Chrome counters for /api/health. */
    public Map<String, Object> persistentChromeReport() {
        return ChromeCdp.report();
    }

    public String lastBuildTimings() {
        return lastBuildTimings;
    }

    private void recordTiming(String docId, String step, long startNanos) {
        long ms = (System.nanoTime() - startNanos) / 1_000_000;
        synchronized (buildTimings) {
            String prev = buildTimings.getOrDefault(docId, "");
            String next = prev + (prev.isEmpty() ? "" : "; ") + step + " " + ms + "ms";
            buildTimings.put(docId, next.length() > 1500 ? next.substring(next.length() - 1500) : next);
            lastBuildTimings = "doc " + docId + ": " + buildTimings.get(docId);
            if (buildTimings.size() > 5) buildTimings.remove(buildTimings.keySet().iterator().next());
        }
    }
    private final Map<String, ProgressInfo> progressTracker = new ConcurrentHashMap<>();
    private final Map<String, String> fontBase64Cache = new ConcurrentHashMap<>();

    @Value("${scribd.cache.dir:cache}")
    private String cacheDirPath;

    @Value("${scribd.default.cookie:}")
    private String defaultCookie;

    /** Chrome processes rendering chunks at the same time; 0 = pick from machine memory and CPUs. */
    @Value("${scribd.render.parallelism:0}")
    private int renderParallelism;

    /** Pages per Chrome render; 0 = pick from machine memory. */
    @Value("${scribd.render.chunk-pages:0}")
    private int renderChunkPages;

    static long machineMemoryBytes() {
        try {
            java.lang.management.OperatingSystemMXBean os = java.lang.management.ManagementFactory.getOperatingSystemMXBean();
            if (os instanceof com.sun.management.OperatingSystemMXBean sun) {
                return sun.getTotalMemorySize(); // container-aware on JDK 17+
            }
        } catch (Throwable ignored) {}
        return Runtime.getRuntime().maxMemory() * 4;
    }

    /** Small servers (e.g. 512 MB) render one small chunk at a time; bigger machines run several in parallel. */
    int effectiveParallelism() {
        if (renderParallelism > 0) return renderParallelism;
        long mem = machineMemoryBytes();
        int cpus = Runtime.getRuntime().availableProcessors();
        if (mem < 1_500L * 1024 * 1024) return 1;
        long byMem = (mem - 1_024L * 1024 * 1024) / (600L * 1024 * 1024);
        return (int) Math.max(1, Math.min(4, Math.min(cpus, byMem)));
    }

    /**
     * Largest PDF this machine can build without running out of memory. A 512 MB host (Render free)
     * crashed on a 477-page book, so small machines get a limit; others are not limited.
     */
    int pdfMaxPages() {
        if (configuredPdfMaxPages != 0) return configuredPdfMaxPages < 0 ? Integer.MAX_VALUE : configuredPdfMaxPages;
        long mem = machineMemoryBytes();
        if (mem < 1_500L * 1024 * 1024) return 150;
        if (mem < 3_000L * 1024 * 1024) return 600;
        return Integer.MAX_VALUE;
    }

    int effectiveChunkPages(int pageCount) {
        if (renderChunkPages > 0) return renderChunkPages;
        if (machineMemoryBytes() < 1_500L * 1024 * 1024) return 12; // measured on Render free: 12 pages ~18 s, 24 pages ~86 s (memory pressure)
        return 12;
    }

    public ScribdService(HeadlessBrowserService headlessBrowserService, BrandingService brandingService,
                         DownloadQueue downloadQueue) {
        this.headlessBrowserService = headlessBrowserService;
        this.brandingService = brandingService;
        this.downloadQueue = downloadQueue;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public ProgressInfo getProgress(String docId) {
        return progressTracker.getOrDefault(docId, new ProgressInfo("idle", 0, 1, 0, "Ready"));
    }

    public void updateProgress(String docId, String status, int current, int total, int percent, String message) {
        progressTracker.put(docId, new ProgressInfo(status, current, total, percent, message));
    }

    public String extractDocId(String url) {
        if (url == null || url.isBlank()) return null;
        Pattern p = Pattern.compile("/(?:document|doc|presentation|read|embeds)/(\\d+)");
        Matcher m = p.matcher(url);
        return m.find() ? m.group(1) : null;
    }

    public DocInfo extractDocInfo(String targetUrl, String cookieStr) throws Exception {
        String docId = extractDocId(targetUrl);
        if (docId == null) {
            throw new IllegalArgumentException("Invalid Scribd document URL format");
        }
        requireNotBlocked(docId);

        if ((cookieStr == null || cookieStr.isBlank()) && metaCache.containsKey(docId)) {
            return metaCache.get(docId);
        }

        String effectiveCookie = (cookieStr != null && !cookieStr.isBlank()) ? cookieStr : defaultCookie;

        String title = "Scribd_Document_" + docId;
        String authorName = "Scribd Author";
        String thumbnailUrl = "";
        boolean oembedFound = false;
        // Tells "Scribd is unreachable" (no response at all) apart from "document not found" (Scribd answered).
        int scribdAnswered = 0;
        int networkFailures = 0;

        // 1. Fetch oEmbed metadata
        try {
            String oembedUrl = "https://www.scribd.com/services/oembed?url=https://www.scribd.com/document/" + docId + "&format=json";
            HttpRequest req = buildRequest(oembedUrl, effectiveCookie, Duration.ofSeconds(8));
            HttpResponse<String> resp = sendWithDeadline(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            scribdAnswered++;
            if (resp.statusCode() == 200) {
                oembedFound = true;
                JsonNode root = objectMapper.readTree(MojibakeFixer.fix(resp.body()));
                if (root.has("title")) title = root.get("title").asText(title);
                if (root.has("author_name")) authorName = root.get("author_name").asText(authorName);
                if (root.has("thumbnail_url")) thumbnailUrl = root.get("thumbnail_url").asText("");
            }
        } catch (Exception e) {
            if (e instanceof IOException) networkFailures++;
            log.warn("oEmbed fetch failed for doc {}: {}", docId, e.getMessage());
        }

        // 2. Comprehensive Multi-Endpoint Discovery (covers embeds, presentations, mobile, standard)
        List<String> urlsToTry = Arrays.asList(
                "https://www.scribd.com/embeds/" + docId + "/content",
                "https://www.scribd.com/document/" + docId,
                "https://www.scribd.com/presentation/" + docId,
                "https://www.scribd.com/doc/" + docId,
                "https://www.scribd.com/read/" + docId,
                "https://www.scribd.com/mobile/documents/" + docId
        );

        Map<Integer, String[]> pagesDict = new ConcurrentHashMap<>();
        Set<String> assetKeys = ConcurrentHashMap.newKeySet();
        int totalPageCount = 1;
        List<String> extractedLines = new CopyOnWriteArrayList<>();
        Map<Integer, List<String>> perPageTextMap = new ConcurrentHashMap<>();

        for (String fetchUrl : urlsToTry) {
            try {
                HttpRequest req = buildRequest(fetchUrl, effectiveCookie, Duration.ofSeconds(10));
                HttpResponse<String> resp = sendWithDeadline(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                scribdAnswered++;
                if (resp.statusCode() != 200) continue;
                String html = MojibakeFixer.fix(resp.body());

                // Extract asset keys
                Matcher mAsset = Pattern.compile("html\\.scribd(?:assets)?\\.com/([a-zA-Z0-9]+)/").matcher(html);
                while (mAsset.find()) {
                    assetKeys.add(mAsset.group(1));
                }

                // Extract direct image matches: images/NUM-HASH.ext
                Matcher mImg = Pattern.compile("images/(\\d+)-([a-zA-Z0-9]+)\\.(jpg|png|webp|svg)").matcher(html);
                while (mImg.find()) {
                    int num = Integer.parseInt(mImg.group(1));
                    pagesDict.put(num, new String[]{mImg.group(2), mImg.group(3)});
                }

                // Extract contentUrls
                Matcher mContent = Pattern.compile("contentUrl:\\s*[\"'](https://html\\.scribd(?:assets)?\\.com/[^\"']+)[\"']").matcher(html);
                while (mContent.find()) {
                    String cu = mContent.group(1);
                    Matcher mCu = Pattern.compile("pages/(\\d+)-([a-zA-Z0-9]+)\\.jsonp").matcher(cu);
                    if (mCu.find()) {
                        int num = Integer.parseInt(mCu.group(1));
                        pagesDict.putIfAbsent(num, new String[]{mCu.group(2), "png"});
                    }
                }

                // Extract JSONP matches: pages/NUM-HASH.jsonp
                Matcher mJsonp = Pattern.compile("pages/(\\d+)-([a-zA-Z0-9]+)\\.jsonp").matcher(html);
                while (mJsonp.find()) {
                    int num = Integer.parseInt(mJsonp.group(1));
                    pagesDict.putIfAbsent(num, new String[]{mJsonp.group(2), "png"});
                }

                // Extract absimg matches
                Matcher mAbsImg = Pattern.compile("(?:orig|data-src|src)=[\"'](https?://html\\.scribd(?:assets)?\\.com/[^/]+/images/(\\d+)-([a-zA-Z0-9]+)\\.(jpg|png|webp))[\"']").matcher(html);
                while (mAbsImg.find()) {
                    int num = Integer.parseInt(mAbsImg.group(2));
                    pagesDict.put(num, new String[]{mAbsImg.group(3), mAbsImg.group(4)});
                }

                // Extract page counts
                Matcher mPc1 = Pattern.compile("page_count[\"']?\\s*:\\s*(\\d+)").matcher(html);
                while (mPc1.find()) totalPageCount = Math.max(totalPageCount, Integer.parseInt(mPc1.group(1)));

                Matcher mPc2 = Pattern.compile("pageCount[\"']?\\s*:\\s*(\\d+)").matcher(html);
                while (mPc2.find()) totalPageCount = Math.max(totalPageCount, Integer.parseInt(mPc2.group(1)));

                Matcher mPc3 = Pattern.compile("pageNum[\"']?\\s*:\\s*(\\d+)").matcher(html);
                while (mPc3.find()) totalPageCount = Math.max(totalPageCount, Integer.parseInt(mPc3.group(1)));

                // Extract per-page text layers
                for (int pNum = 1; pNum <= totalPageCount; pNum++) {
                    Pattern pText = Pattern.compile("id=[\"']page" + pNum + "[\"']([\\s\\S]*?)(?=<div[^>]+id=[\"']page\\d+[\"']|</body>|$)", Pattern.CASE_INSENSITIVE);
                    Matcher mTxt = pText.matcher(html);
                    if (mTxt.find()) {
                        String section = mTxt.group(1);
                        Matcher mSpans = Pattern.compile("<span[^>]*>(.*?)</span>").matcher(section);
                        List<String> pageLines = new ArrayList<>();
                        while (mSpans.find()) {
                            String text = mSpans.group(1).replaceAll("<[^>]+>", "").trim();
                            if (!text.isEmpty() && !text.toLowerCase().startsWith("scribd")) {
                                pageLines.add(text);
                            }
                        }
                        if (!pageLines.isEmpty()) {
                            perPageTextMap.put(pNum, pageLines);
                            for (String line : pageLines) {
                                if (!extractedLines.contains(line)) {
                                    extractedLines.add(line);
                                }
                            }
                        }
                    }
                }

                if (pagesDict.size() >= totalPageCount && pagesDict.size() > 1) {
                    break;
                }
            } catch (Exception e) {
                log.warn("Scraping endpoint {} failed for doc {}: {}", fetchUrl, docId, e.getMessage());
                if (e instanceof IOException) networkFailures++;
                if (scribdAnswered == 0 && networkFailures >= 2) {
                    // Nothing from Scribd has answered: the network can't reach it, so further tries only add delay.
                    break;
                }
            }
        }

        if (scribdAnswered == 0 && networkFailures > 0) {
            throw new IllegalStateException(SCRIBD_UNREACHABLE + ": could not connect to Scribd from this server (network timeout)");
        }

        String primaryAssetKey = assetKeys.isEmpty() ? null : assetKeys.iterator().next();
        List<PageItem> pageItems = new ArrayList<>();
        List<Integer> sortedKeys = new ArrayList<>(pagesDict.keySet());
        Collections.sort(sortedKeys);

        if (primaryAssetKey != null) {
            for (int pNum : sortedKeys) {
                String[] pair = pagesDict.get(pNum);
                String hash = pair[0];
                String ext = pair[1];
                String url = "https://html.scribdassets.com/" + primaryAssetKey + "/images/" + pNum + "-" + hash + "." + ext;
                pageItems.add(new PageItem(pNum, hash, ext, url));
            }
        }
        totalPageCount = Math.max(totalPageCount, pageItems.size());

        if (!oembedFound && assetKeys.isEmpty() && pagesDict.isEmpty() && extractedLines.isEmpty()) {
            // Nothing on Scribd answered for this ID: it does not exist, was removed, or is private.
            throw new IllegalStateException("Document not found or private (404)");
        }

        String safeTitle = title.replaceAll("[^a-zA-Z0-9_\\-\\.]", "_").trim();
        if (safeTitle.isEmpty()) {
            safeTitle = "Document_" + docId;
        }

        List<List<String>> perPageTextList = new ArrayList<>();
        for (int i = 1; i <= totalPageCount; i++) {
            perPageTextList.add(perPageTextMap.getOrDefault(i, Collections.emptyList()));
        }

        DocInfo info = new DocInfo();
        info.setSuccess(true);
        info.setDocId(docId);
        info.setTitle(MojibakeFixer.fix(title));
        info.setSafeTitle(safeTitle);
        info.setAuthor(MojibakeFixer.fix(authorName));
        info.setThumbnailUrl(thumbnailUrl);
        info.setPageCount(Math.max(1, totalPageCount));
        info.setPageImages(pageItems);
        info.setAssetKey(primaryAssetKey);
        info.setExtractedLines(extractedLines.subList(0, Math.min(50, extractedLines.size())));
        info.setPerPageText(perPageTextList);
        info.setTargetUrl(targetUrl);
        info.setHasCookie(effectiveCookie != null && !effectiveCookie.isBlank());

        if (cookieStr == null || cookieStr.isBlank()) {
            metaCache.put(docId, info);
        }

        return info;
    }

    /**
     * Builds (or reuses from cache) the requested file and applies site branding to it.
     * Branding is idempotent, so cache hits are branded once and then served as is.
     */
    public record DownloadResult(File file, DocInfo info) {}

    private final java.util.concurrent.atomic.AtomicBoolean prebuilding = new java.util.concurrent.atomic.AtomicBoolean();
    private final ExecutorService prebuildExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "pdf-prebuild");
        t.setDaemon(true);
        return t;
    });

    /**
     * Starts building a document's PDF right after it is looked up ("Get Document"), so the work is
     * under way (or done) by the time the visitor clicks Download; that request then waits for this
     * build and gets the finished file. Only one prebuild runs at a time, and only when no real
     * download is waiting, so visitors who never download cannot hold up anyone else.
     */
    public void prebuildPdfAsync(String targetUrl, DocInfo info) {
        String docId = extractDocId(targetUrl);
        if (docId == null || info == null) return;
        if (info.getPageCount() > pdfMaxPages() || cachedFileFor(docId, "pdf").length() > 1000) return;
        if (!downloadQueue.idle() || !prebuilding.compareAndSet(false, true)) return;
        try {
            prebuildExecutor.submit(() -> {
                try {
                    downloadDocument(targetUrl, "pdf", null);
                    log.info("Prebuilt PDF for doc {}", docId);
                } catch (Exception e) {
                    log.info("Prebuild of doc {} did not finish: {}", docId, e.getMessage());
                } finally {
                    prebuilding.set(false);
                }
            });
        } catch (Exception e) {
            prebuilding.set(false);
        }
    }

    public DownloadResult downloadDocument(String targetUrl, String format, String cookieStr) throws Exception {
        String docId = extractDocId(targetUrl);
        if (docId == null) {
            throw new IllegalArgumentException("Invalid Scribd document URL");
        }
        String fmt = (format != null ? format.trim().toLowerCase() : "pdf");
        // Looked up once per download and reused for the build, the branding and the file name.
        long tInfo = System.nanoTime();
        synchronized (buildTimings) { buildTimings.remove(docId); }
        DocInfo info = extractDocInfo(targetUrl, cookieStr);
        recordTiming(docId, "info", tInfo);
        int pages = Math.max(1, info.getPageCount());
        int maxPages = pdfMaxPages();
        if ("pdf".equals(fmt) && pages > maxPages
                && !((cookieStr == null || cookieStr.isBlank()) && cachedFileFor(docId, fmt).length() > 1000)) {
            throw new IllegalStateException(TOO_LARGE_FOR_PDF + ": this document has " + pages
                    + " pages; this server can build PDFs of up to " + maxPages + " pages");
        }

        // A file already built for this document is served without waiting in the download line.
        boolean cached = (cookieStr == null || cookieStr.isBlank()) && cachedFileFor(docId, fmt).length() > 1000;
        File file = downloadQueue.run(docId + "_" + fmt, cached,
                ahead -> updateProgress(docId, "queued", 0, pages, 2, ahead == 0
                        ? "You're next in line, starting soon..."
                        : "Waiting in line: " + ahead + (ahead == 1 ? " download" : " downloads") + " ahead of you..."),
                () -> {
                    File built = buildDocument(targetUrl, fmt, cookieStr, info);
                    if ("pdf".equals(fmt) && compressImages && !cached && built.length() > 2_000_000) {
                        // Chrome stores page pictures losslessly; shrink them (no visible change). Runs after
                        // all Chrome work for this file, in its own short-lived process (see ImageCompressor).
                        updateProgress(docId, "rendering", pages, pages, 97, "Optimizing file size...");
                        long tCmp = System.nanoTime();
                        String r = com.scribddl.util.ImageCompressor.compressInChildProcess(built, 96, 300);
                        log.info("Picture compression for doc {}: {}", docId, r);
                        recordTiming(docId, "compress", tCmp);
                    }
                    if (brandingService.isEnabled()) {
                        updateProgress(docId, "rendering", pages, pages, 98, "Finalizing file...");
                        long tBrand = System.nanoTime();
                        brandingService.apply(built, fmt, info.getTitle());
                        recordTiming(docId, "branding", tBrand);
                        updateProgress(docId, "complete", pages, pages, 100, "Your file is ready!");
                    }
                    return built;
                });
        return new DownloadResult(file, info);
    }

    /** Pages of the document that carry real text on Scribd. */
    static int sourceTextPageCount(DocInfo info) {
        List<List<String>> pages = info.getPerPageText();
        if (pages == null) return 0;
        int n = 0;
        for (List<String> lines : pages) {
            int chars = 0;
            for (String l : lines) chars += l.strip().length();
            if (chars >= 20) n++;
        }
        return n;
    }

    /**
     * True when the PDF lost text: fewer than half of the pages that have text on Scribd have text in
     * the file. Lines with the brand name (the badge on every page) are ignored, and only the
     * document's own pages are checked, not the branding page added at the end.
     */
    boolean missingText(PDDocument doc, DocInfo info) throws IOException {
        int expected = sourceTextPageCount(info);
        if (expected == 0) return false;
        int pages = Math.min(doc.getNumberOfPages(), Math.max(1, info.getPageCount()));
        PDFTextStripper stripper = new PDFTextStripper();
        String brand = brandingService.name();
        int withText = 0;
        for (int i = 1; i <= pages; i++) {
            stripper.setStartPage(i);
            stripper.setEndPage(i);
            if (hasOwnText(stripper.getText(doc), brand)) withText++;
        }
        return withText * 2 < expected;
    }

    static boolean hasOwnText(String pageText, String brand) {
        int chars = 0;
        for (String line : pageText.split("\\R")) {
            if (line.contains("Downloaded from") || (brand != null && !brand.isBlank() && line.contains(brand))) continue;
            chars += line.strip().length();
        }
        return chars >= 20;
    }

    /** A direct Scribd download must really be the requested file, not an HTML login or error page. */
    static boolean looksLikeFormat(byte[] raw, String fmt) {
        if ("pdf".equals(fmt)) return raw.length > 4 && raw[0] == '%' && raw[1] == 'P' && raw[2] == 'D' && raw[3] == 'F';
        if ("docx".equals(fmt)) return raw.length > 2 && raw[0] == 'P' && raw[1] == 'K';
        String head = new String(raw, 0, Math.min(raw.length, 200), StandardCharsets.UTF_8).stripLeading().toLowerCase();
        return !head.startsWith("<");
    }

    private File cachedFileFor(String docId, String fmt) {
        return Paths.get(cacheDirPath).resolve(docId + "_" + fmt + "." + fmt).toFile();
    }

    public String brandedFileName(String safeTitle, String format) {
        return brandingService.brandedFileName(safeTitle, format);
    }

    private File buildDocument(String targetUrl, String format, String cookieStr, DocInfo docInfo) throws Exception {
        String docId = extractDocId(targetUrl);
        if (docId == null) {
            throw new IllegalArgumentException("Invalid Scribd document URL");
        }

        String fmt = (format != null ? format.trim().toLowerCase() : "pdf");
        String effectiveCookie = (cookieStr != null && !cookieStr.isBlank()) ? cookieStr : defaultCookie;

        Path cacheDir = Paths.get(cacheDirPath);
        Files.createDirectories(cacheDir);
        File cachedFile = cachedFileFor(docId, fmt);

        int pageCount = docInfo.getPageCount();
        String safeTitle = docInfo.getSafeTitle();
        String title = docInfo.getTitle();

        // Fast Cache Hit Check (with validation to auto-invalidate stale/blank text runs)
        if ((cookieStr == null || cookieStr.isBlank()) && cachedFile.exists() && cachedFile.length() > 1000) {
            boolean validCache = true;
            if ("pdf".equals(fmt)) {
                try (PDDocument checkDoc = Loader.loadPDF(cachedFile, IOUtils.createTempFileOnlyStreamCache())) {
                    PDFTextStripper stripper = new PDFTextStripper();
                    String txt = stripper.getText(checkDoc).trim();
                    // Pages that have text on Scribd must have text in the file too (the branding badge does not count)
                    if (missingText(checkDoc, docInfo)) {
                        log.info("Invalidating cached PDF that lost the text of its pages for doc {}", docId);
                        validCache = false;
                        cachedFile.delete();
                    } else if (MojibakeFixer.looksLikeMojibake(txt)) {
                        log.info("Invalidating cached PDF with garbled (mojibake) text for doc {}", docId);
                        validCache = false;
                        cachedFile.delete();
                    }
                } catch (Exception e) {
                    validCache = false;
                    cachedFile.delete();
                }
            } else if ("docx".equals(fmt)) {
                // Older versions saved HTML with a .docx name; Word rejects those, so rebuild them as real .docx.
                if (!DocxWriter.isZip(cachedFile)) {
                    log.info("Invalidating legacy HTML .docx cache for doc {}", docId);
                    validCache = false;
                    cachedFile.delete();
                }
            } else if ("txt".equals(fmt)) {
                try {
                    String txt = Files.readString(cachedFile.toPath(), StandardCharsets.UTF_8);
                    if (MojibakeFixer.looksLikeMojibake(txt)) {
                        log.info("Invalidating cached {} with garbled (mojibake) text for doc {}", fmt, docId);
                        validCache = false;
                        cachedFile.delete();
                    } else if (!txt.contains("----- Page ")) {
                        // Older versions only kept the first 50 lines; rebuild with the full text.
                        log.info("Invalidating legacy partial TXT cache for doc {}", docId);
                        validCache = false;
                        cachedFile.delete();
                    }
                } catch (Exception e) {
                    validCache = false;
                    cachedFile.delete();
                }
            }
            if (validCache) {
                updateProgress(docId, "complete", pageCount, pageCount, 100, "Instant cache hit (" + pageCount + " pages)!");
                return cachedFile;
            }
        }

        updateProgress(docId, "starting", 0, pageCount, 5, "Analyzing document structure (" + pageCount + " pages)...");

        // 1. Direct Official Scribd Session Download (if cookie provided)
        if (effectiveCookie != null && !effectiveCookie.isBlank()) {
            try {
                String directUrl = "https://www.scribd.com/document_downloads/" + docId + "?extension=" + fmt;
                HttpRequest req = buildRequest(directUrl, effectiveCookie, Duration.ofSeconds(12));
                HttpResponse<byte[]> resp = sendWithDeadline(req, HttpResponse.BodyHandlers.ofByteArray());
                byte[] raw = resp.body();
                if (raw != null && raw.length > 2000 && looksLikeFormat(raw, fmt)) {
                    Files.write(cachedFile.toPath(), raw);
                    updateProgress(docId, "complete", pageCount, pageCount, 100, "Downloaded via direct Scribd session!");
                    return cachedFile;
                }
            } catch (Exception e) {
                log.info("Direct session download fallback to asset compilation: {}", e.getMessage());
            }
        }

        // 2/3. TXT and DOCX: full text of every page (from the embed text layers), written as real files
        if ("txt".equals(fmt) || "docx".equals(fmt)) {
            List<List<String>> pages = extractFullText(docId, effectiveCookie, docInfo);
            String author = docInfo.getAuthor();
            List<String> meta = List.of("Author: " + author, "Pages: " + pageCount, "Scribd ID: " + docId);
            if ("txt".equals(fmt)) {
                StringBuilder sb = new StringBuilder();
                sb.append(title).append('\n');
                for (String m : meta) sb.append(m).append('\n');
                for (int i = 0; i < pages.size(); i++) {
                    sb.append("\n----- Page ").append(i + 1).append(" -----\n\n");
                    for (String line : pages.get(i)) sb.append(line).append('\n');
                }
                Files.writeString(cachedFile.toPath(), "﻿" + MojibakeFixer.fix(sb.toString()), StandardCharsets.UTF_8);
                updateProgress(docId, "complete", pageCount, pageCount, 100, "TXT document ready!");
            } else {
                DocxWriter.write(cachedFile, MojibakeFixer.fix(title), MojibakeFixer.fix(author), meta, pages);
                updateProgress(docId, "complete", pageCount, pageCount, 100, "Word document ready!");
            }
            return cachedFile;
        }

        // 4. PDF TIER 1: Authentic Headless Browser Rendering with On-Demand Chunking (1:1 Vector PDF)
        // No page cap: chunks are buffered on disk (rendered in parallel when the machine has the memory)
        // and the merge is linear, so long books render fine. The image stitcher below only has page backgrounds (text pages
        // come out blank), so it must stay a last resort.
        if (headlessBrowserService.isAvailable()) {
            updateProgress(docId, "rendering", 0, pageCount, 10, "Preparing 1:1 vector layout (" + pageCount + " pages)...");
            long tPrep = System.nanoTime();
            EmbedDocumentSession session = prepareEmbedSession(docId, effectiveCookie, docInfo.getAssetKey(), pageCount);
            recordTiming(docId, "prepare", tPrep);
            if (session != null) {
                int chunkSize = effectiveChunkPages(pageCount);
                int totalChunks = (int) Math.ceil((double) pageCount / chunkSize);
                int parallelism = Math.min(effectiveParallelism(), totalChunks);
                log.info("Rendering doc {}: {} pages in {} chunks of {} pages, {} in parallel", docId, pageCount, totalChunks, chunkSize, parallelism);

                // Chunks render in parallel (each in its own Chrome) and are collected back in page order.
                ExecutorService renderPool = Executors.newFixedThreadPool(parallelism);
                List<Future<File>> chunkFutures = new ArrayList<>();
                AtomicInteger pagesDone = new AtomicInteger(0);
                AtomicInteger chunksDone = new AtomicInteger(0);
                for (int c = 0; c < totalChunks; c++) {
                    final int startP = c * chunkSize + 1;
                    final int endP = Math.min(pageCount, (c + 1) * chunkSize);
                    chunkFutures.add(renderPool.submit(() -> {
                        File f = renderChunkResilient(session, docInfo, effectiveCookie, docId, startP, endP);
                        int pages = pagesDone.addAndGet(endP - startP + 1);
                        int pct = 15 + (int) ((chunksDone.incrementAndGet() / (double) totalChunks) * 80);
                        updateProgress(docId, "rendering", pages, pageCount, pct, "Rendering vector pages " + pages + "/" + pageCount + "...");
                        return f;
                    }));
                }

                List<File> tempChunkPdfs = new ArrayList<>();
                boolean allSucceeded = true;
                for (int c = 0; c < chunkFutures.size(); c++) {
                    File f = null;
                    try {
                        f = chunkFutures.get(c).get();
                    } catch (Exception e) {
                        log.warn("Chunk {} of doc {} threw: {}", c + 1, docId, e.getMessage());
                    }
                    if (f == null) {
                        log.warn("Chunk {} failed for doc {} even after self-healing", c + 1, docId);
                        allSucceeded = false;
                        chunkFutures.forEach(fu -> fu.cancel(true));
                        // collect files from chunks that did finish so they get cleaned up below
                        for (Future<File> fu : chunkFutures) {
                            try {
                                if (fu.isDone() && !fu.isCancelled() && fu.get() != null) tempChunkPdfs.add(fu.get());
                            } catch (Exception ignored) {}
                        }
                        break;
                    }
                    tempChunkPdfs.add(f);
                }
                renderPool.shutdownNow();
                if (!allSucceeded) {
                    for (File f : tempChunkPdfs) {
                        try { f.delete(); } catch (Exception ignored) {}
                    }
                    tempChunkPdfs.clear();
                }

                if (allSucceeded && !tempChunkPdfs.isEmpty()) {
                    try {
                        // NOTE: importPage() keeps lazy references to the source document's streams, so closing
                        // each chunk before save() produced corrupted fonts/images. Use PDFMergerUtility instead,
                        // which fully copies every chunk, buffered via temp files to keep heap usage low.
                        if (tempChunkPdfs.size() == 1) {
                            Files.copy(tempChunkPdfs.get(0).toPath(), cachedFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                        } else {
                            PDFMergerUtility merger = new PDFMergerUtility();
                            for (File chunkFile : tempChunkPdfs) {
                                merger.addSource(chunkFile);
                            }
                            merger.setDestinationFileName(cachedFile.getAbsolutePath());
                            // NO_COMPRESSION disables only object-stream packing; page content stays compressed.
                            // PDFBox 3.0.2's object-stream pool is O(n^2) and hangs for minutes on 150+ page merges.
                            long tMerge = System.nanoTime();
                            merger.mergeDocuments(IOUtils.createTempFileOnlyStreamCache(), CompressParameters.NO_COMPRESSION);
                            recordTiming(docId, "merge", tMerge);
                        }
                        updateProgress(docId, "complete", pageCount, pageCount, 100, "Complete " + pageCount + "-page vector PDF ready!");
                        return cachedFile;
                    } catch (Exception e) {
                        log.warn("Failed to merge PDF chunks for doc {}: {}", docId, e.getMessage());
                    } finally {
                        for (File f : tempChunkPdfs) {
                            try { f.delete(); } catch (Exception ignored) {}
                        }
                    }
                }
            }
            log.info("Headless rendering unavailable or incomplete for doc {}. Seamlessly activating High-Res Image Stitcher.", docId);
        }

        // The image stitcher below only has page pictures, so pages with text would come out blank.
        // For such documents, report the failure instead of serving (and caching) a blank file.
        int sourceTextPages = sourceTextPageCount(docInfo);
        if (sourceTextPages > 0) {
            log.warn("Vector rendering failed for doc {} ({} of {} pages have text); not falling back to page images",
                    docId, sourceTextPages, pageCount);
            throw new IllegalStateException(RENDER_FAILED + ": the PDF could not be built with its text right now");
        }

        // 5. PDF TIER 2: Fast Parallel Image Assembly & Disk-Buffered Streaming Stitcher
        List<PageItem> pageImages = docInfo.getPageImages();
        String assetKey = docInfo.getAssetKey();
        if (pageImages != null && !pageImages.isEmpty() && assetKey != null) {
            int totalImgs = pageImages.size();
            updateProgress(docId, "downloading", 0, totalImgs, 10, "Starting fast parallel download (0/" + totalImgs + ")...");

            Map<Integer, File> tempFileMap = new ConcurrentHashMap<>();
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            AtomicInteger downloadedCount = new AtomicInteger(0);

            for (int i = 0; i < totalImgs; i++) {
                final int pageIdx = i;
                final PageItem item = pageImages.get(i);
                futures.add(CompletableFuture.runAsync(() -> {
                    File imgFile = downloadPageImageToFile(item, assetKey, effectiveCookie);
                    if (imgFile != null) {
                        tempFileMap.put(pageIdx, imgFile);
                    }
                    int done = downloadedCount.incrementAndGet();
                    if (done % 5 == 0 || done == totalImgs) {
                        int pct = 10 + (int) ((done / (double) totalImgs) * 75);
                        updateProgress(docId, "downloading", done, totalImgs, pct, "Downloaded " + done + "/" + totalImgs + " pages...");
                    }
                }, downloadExecutor));
            }

            try {
                CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get(65, TimeUnit.SECONDS);
            } catch (Exception e) {
                log.warn("Parallel download completed with partial or timeout for doc {}: {}", docId, e.getMessage());
            }

            updateProgress(docId, "rendering", totalImgs, totalImgs, 85, "Assembling " + tempFileMap.size() + " pages into PDF...");

            try (PDDocument document = new PDDocument()) {
                for (int i = 0; i < totalImgs; i++) {
                    File imgFile = tempFileMap.remove(i);
                    if (imgFile != null) {
                        try {
                            BufferedImage img = ImageIO.read(imgFile);
                            if (img != null) {
                                int iw = img.getWidth();
                                int ih = img.getHeight();

                                if (ih > iw * 1.8) {
                                    int pageH = (int) (iw * 1.414);
                                    if (ih >= iw * 2.5) {
                                        int y = 0;
                                        while (y < ih) {
                                            int currentSliceHeight = Math.min(pageH, ih - y);
                                            BufferedImage slice = img.getSubimage(0, y, iw, currentSliceHeight);
                                            addImagePageToPdf(document, slice);
                                            slice.flush();
                                            y += pageH;
                                        }
                                    } else {
                                        int h2 = ih / 2;
                                        BufferedImage slice1 = img.getSubimage(0, 0, iw, h2);
                                        BufferedImage slice2 = img.getSubimage(0, h2, iw, ih - h2);
                                        addImagePageToPdf(document, slice1);
                                        addImagePageToPdf(document, slice2);
                                        slice1.flush();
                                        slice2.flush();
                                    }
                                } else {
                                    addImagePageToPdf(document, img);
                                }
                                img.flush();
                            }
                        } finally {
                            try { imgFile.delete(); } catch (Exception ignored) {}
                        }
                    }
                }

                if (document.getNumberOfPages() > 0) {
                    document.save(cachedFile);
                    updateProgress(docId, "complete", document.getNumberOfPages(), document.getNumberOfPages(), 100,
                            "Complete " + document.getNumberOfPages() + "-page PDF ready!");
                    return cachedFile;
                }
            } catch (Exception e) {
                log.error("Disk-buffered image assembly failed for doc {}: {}", docId, e.getMessage());
            }
        }

        // 6. PDF TIER 3: Text Layer Canvas Engine (Self-Healing Typography Fallback)
        List<List<String>> perPageText = docInfo.getPerPageText();
        updateProgress(docId, "assembling", pageCount, pageCount, 90, "Assembling text pages into PDF...");

        try (PDDocument document = new PDDocument()) {
            for (int pIdx = 1; pIdx <= pageCount; pIdx++) {
                List<String> lines = (pIdx - 1 < perPageText.size()) ? perPageText.get(pIdx - 1) : Collections.emptyList();
                BufferedImage canvas = new BufferedImage(1240, 1754, BufferedImage.TYPE_INT_RGB);
                Graphics2D g2d = canvas.createGraphics();
                g2d.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g2d.setColor(Color.WHITE);
                g2d.fillRect(0, 0, 1240, 1754);

                g2d.setColor(new Color(30, 58, 138));
                g2d.fillRect(0, 0, 1240, 80);
                g2d.setColor(Color.WHITE);
                g2d.drawString(title + " • Page " + pIdx + " of " + pageCount, 40, 48);

                g2d.setColor(new Color(203, 213, 225));
                g2d.fillRect(40, 95, 1160, 2);

                g2d.setColor(new Color(15, 23, 42));
                int y = 135;
                for (String token : lines) {
                    if (y > 1650) break;
                    g2d.drawString(token, 60, y);
                    y += 30;
                }

                g2d.setColor(new Color(148, 163, 184));
                g2d.drawString("Exported from Scribd • Page " + pIdx + " of " + pageCount, 60, 1680);
                g2d.dispose();

                addImagePageToPdf(document, canvas);
            }

            document.save(cachedFile);
            updateProgress(docId, "complete", pageCount, pageCount, 100, "Complete " + pageCount + "-page PDF ready!");
            return cachedFile;
        }
    }

    /**
     * Renders pages startP..endP to a temp PDF and heals failures instead of giving up on the whole document:
     * 1. render the chunk and verify every page that has text in the source still has text in the PDF;
     * 2. on failure, render it again;
     * 3. still failing: render page by page, and only a page that cannot be rendered at all falls back to
     *    its page image. A document never silently ends up with blank pages.
     */
    private File renderChunkResilient(EmbedDocumentSession session, DocInfo docInfo, String cookie,
                                      String docId, int startP, int endP) {
        if (endP - startP + 1 > session.memorySafePages) {
            // An earlier part of this document needed smaller pieces to fit in memory: go straight to that size.
            return renderInPieces(session, docInfo, cookie, docId, startP, endP, session.memorySafePages);
        }
        for (int attempt = 1; attempt <= 2; attempt++) {
            byte[] pdf = renderVerified(session, docId, startP, endP, false);
            if (pdf != null) return writeTempPdf(docId, startP, pdf);
            if (headlessBrowserService.lastRenderStoppedForMemory() && endP > startP) {
                // Chrome was stopped near the server's memory limit: halve the piece size for the rest of the document.
                int pieces = Math.max(1, (endP - startP + 2) / 2);
                session.memorySafePages = Math.min(session.memorySafePages, pieces);
                log.warn("Memory: doc {} now prints {} pages per Chrome (pages {}-{} did not fit)", docId, session.memorySafePages, startP, endP);
                return renderInPieces(session, docInfo, cookie, docId, startP, endP, session.memorySafePages);
            }
            log.info("Self-heal: re-rendering pages {}-{} of doc {} (attempt {} failed)", startP, endP, docId, attempt);
        }

        List<File> parts = new ArrayList<>();
        try {
            for (int p = startP; p <= endP; p++) {
                byte[] pdf = renderVerified(session, docId, p, p, false);
                if (pdf == null) pdf = renderVerified(session, docId, p, p, true);
                if (pdf == null) {
                    log.warn("Self-heal: page {} of doc {} could not be rendered; using its page image", p, docId);
                    pdf = imagePagePdf(docInfo, cookie, p);
                }
                if (pdf == null) return null;
                parts.add(writeTempPdf(docId, p, pdf));
            }
            if (parts.size() == 1) return parts.remove(0);
            return mergeToTemp(docId, startP, parts);
        } catch (Exception e) {
            log.warn("Self-heal failed for pages {}-{} of doc {}: {}", startP, endP, docId, e.getMessage());
            return null;
        } finally {
            for (File f : parts) {
                try { f.delete(); } catch (Exception ignored) {}
            }
        }
    }

    /** Prints startP..endP as consecutive pieces of at most pieceSize pages and joins them in order. */
    private File renderInPieces(EmbedDocumentSession session, DocInfo docInfo, String cookie,
                                String docId, int startP, int endP, int pieceSize) {
        List<File> parts = new ArrayList<>();
        try {
            for (int s = startP; s <= endP; s += pieceSize) {
                File f = renderChunkResilient(session, docInfo, cookie, docId, s, Math.min(endP, s + pieceSize - 1));
                if (f == null) return null;
                parts.add(f);
            }
            if (parts.size() == 1) return parts.remove(0);
            return mergeToTemp(docId, startP, parts);
        } catch (IOException e) {
            log.warn("Memory: could not join pages {}-{} of doc {}: {}", startP, endP, docId, e.getMessage());
            return null;
        } finally {
            for (File f : parts) {
                try { f.delete(); } catch (Exception ignored) {}
            }
        }
    }

    static final String TTF_PREFIX = "ttf:";
    static final Pattern TTFS_FONT = Pattern.compile(
            "@font-face\\s*\\{[^}]*?url\\(\\s*['\"]?data:[^;,]+;base64,([A-Za-z0-9+/=]+)['\"]?\\s*\\)[^}]*?font-family:\\s*['\"]?ff(\\d+)");

    /** Fonts of older documents: one ttfs.css per group of fonts, each font inline as base64 TrueType. */
    private Map<Integer, String> fetchTtfFonts(String assetKey, String cookie, List<Integer> fontIds) {
        Map<Integer, String> out = new java.util.HashMap<>();
        List<String> names = new ArrayList<>();
        for (int fid : fontIds) names.add("ff" + fid);
        java.util.Collections.sort(names); // same order Scribd's viewer uses
        for (int i = 0; i < names.size(); i += 25) {
            String url = "https://html.scribdassets.com/" + assetKey + "/"
                    + String.join(",", names.subList(i, Math.min(names.size(), i + 25))) + "/12/ttfs.css";
            try {
                HttpResponse<byte[]> resp = sendWithDeadline(buildRequest(url, cookie, Duration.ofSeconds(10)),
                        HttpResponse.BodyHandlers.ofByteArray());
                if (resp.statusCode() != 200) {
                    log.warn("ttfs.css answered {} for {}", resp.statusCode(), url);
                    continue;
                }
                out.putAll(parseTtfsCss(new String(maybeGunzip(resp.body()), StandardCharsets.UTF_8)));
            } catch (Exception e) {
                log.warn("ttfs.css failed for {}: {}", url, e.getMessage());
            }
        }
        return out;
    }

    /** Font id to base64 TrueType data, from Scribd's ttfs.css. */
    static Map<Integer, String> parseTtfsCss(String css) {
        Map<Integer, String> out = new java.util.HashMap<>();
        Matcher m = TTFS_FONT.matcher(css);
        while (m.find()) out.put(Integer.parseInt(m.group(2)), m.group(1));
        return out;
    }

    /** Joins chunk PDFs (in order) into a new temp file; the parts are left for the caller to delete. */
    private static File mergeToTemp(String docId, int startP, List<File> parts) throws IOException {
        File out = File.createTempFile("scribd_chunk_" + docId + "_" + startP + "_joined_", ".pdf");
        PDFMergerUtility merger = new PDFMergerUtility();
        for (File f : parts) merger.addSource(f);
        merger.setDestinationFileName(out.getAbsolutePath());
        merger.mergeDocuments(IOUtils.createTempFileOnlyStreamCache(), CompressParameters.NO_COMPRESSION);
        return out;
    }

    /**
     * Renders a page range with headless Chrome. Unless lenient, the result is rejected when a page
     * that has text in the source comes out without any text (lost content).
     */
    private byte[] renderVerified(EmbedDocumentSession session, String docId, int startP, int endP, boolean lenient) {
        long t0 = System.nanoTime();
        String html = buildChunkHtmlOnDemand(session, startP, endP);
        recordTiming(docId, "p" + startP + "-" + endP + " data", t0);
        if (html == null) return null;
        int expected = endP - startP + 1;
        long t1 = System.nanoTime();
        byte[] pdf = headlessBrowserService.renderHtmlToPdf(html, docId + "_p" + startP, expected);
        recordTiming(docId, "chrome", t1);
        if (pdf == null || pdf.length <= 500 || lenient) return pdf;
        long t2 = System.nanoTime();
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            if (doc.getNumberOfPages() != expected) return pdf; // layout split pages differently; nothing to compare
            PDFTextStripper stripper = new PDFTextStripper();
            for (int i = 0; i < expected; i++) {
                int srcPage = startP + i;
                if (!session.textPages.contains(srcPage)) continue;
                stripper.setStartPage(i + 1);
                stripper.setEndPage(i + 1);
                if (stripper.getText(doc).isBlank()) {
                    log.warn("Verify: page {} of doc {} has text in the source but rendered without text", srcPage, docId);
                    return null;
                }
            }
        } catch (Exception e) {
            log.warn("Verify: could not read rendered pages {}-{} of doc {}: {}", startP, endP, docId, e.getMessage());
            return null;
        }
        recordTiming(docId, "check", t2);
        return pdf;
    }

    private static File writeTempPdf(String docId, int startP, byte[] pdf) {
        try {
            File f = File.createTempFile("scribd_chunk_" + docId + "_" + startP + "_", ".pdf");
            Files.write(f.toPath(), pdf);
            return f;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Last resort for a single page: a one-page PDF made from Scribd's page image. */
    private byte[] imagePagePdf(DocInfo docInfo, String cookie, int pageNum) {
        List<PageItem> items = docInfo.getPageImages();
        if (items == null || docInfo.getAssetKey() == null) return null;
        for (PageItem item : items) {
            if (item.getPage() != pageNum) continue;
            File img = downloadPageImageToFile(item, docInfo.getAssetKey(), cookie);
            if (img == null) return null;
            try (PDDocument doc = new PDDocument()) {
                BufferedImage bi = ImageIO.read(img);
                if (bi == null) return null;
                addImagePageToPdf(doc, bi);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                doc.save(bos);
                return bos.toByteArray();
            } catch (IOException e) {
                return null;
            } finally {
                img.delete();
            }
        }
        return null;
    }

    private File downloadPageImageToFile(PageItem item, String assetKey, String cookie) {
        List<String> extsToTry = new ArrayList<>(Arrays.asList("jpg", "png", "webp"));
        if (item.getPrimaryExt() != null && !item.getPrimaryExt().isBlank() && !extsToTry.contains(item.getPrimaryExt())) {
            extsToTry.add(1, item.getPrimaryExt());
        }

        List<String> domains = Arrays.asList("html.scribdassets.com", "html.scribd.com");

        for (String domain : domains) {
            for (String ext : extsToTry) {
                String imgUrl = "https://" + domain + "/" + assetKey + "/images/" + item.getPage() + "-" + item.getHash() + "." + ext;
                for (int attempt = 0; attempt < 2; attempt++) {
                    try {
                        HttpRequest req = buildRequest(imgUrl, cookie, Duration.ofSeconds(10));
                        HttpResponse<InputStream> resp = sendWithDeadline(req, HttpResponse.BodyHandlers.ofInputStream());
                        if (resp.statusCode() == 200) {
                            File tempFile = File.createTempFile("sc_p" + item.getPage() + "_", "." + ext);
                            tempFile.deleteOnExit();
                            try (InputStream in = resp.body(); FileOutputStream out = new FileOutputStream(tempFile)) {
                                in.transferTo(out);
                            }
                            if (tempFile.length() > 500) {
                                return tempFile;
                            } else {
                                tempFile.delete();
                            }
                        }
                    } catch (Exception ignored) {}
                }
            }
        }
        return null;
    }

    private void addImagePageToPdf(PDDocument document, BufferedImage bufferedImage) throws IOException {
        float width = bufferedImage.getWidth();
        float height = bufferedImage.getHeight();
        PDRectangle pageSize = new PDRectangle(width, height);
        PDPage page = new PDPage(pageSize);
        document.addPage(page);

        // Normalize ARGB/RGBA to solid RGB with white background
        BufferedImage rgbImage;
        if (bufferedImage.getType() != BufferedImage.TYPE_INT_RGB) {
            rgbImage = new BufferedImage(bufferedImage.getWidth(), bufferedImage.getHeight(), BufferedImage.TYPE_INT_RGB);
            Graphics2D g = rgbImage.createGraphics();
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, bufferedImage.getWidth(), bufferedImage.getHeight());
            g.drawImage(bufferedImage, 0, 0, null);
            g.dispose();
        } else {
            rgbImage = bufferedImage;
        }

        PDImageXObject pdImage = JPEGFactory.createFromImage(document, rgbImage, 0.92f);

        try (PDPageContentStream contentStream = new PDPageContentStream(document, page)) {
            contentStream.drawImage(pdImage, 0, 0, width, height);
        }
    }

    public static class EmbedDocumentSession {
        public final String docId;
        public final String assetKey;
        public final String cookie;
        public final String headPart;
        public final String footPart;
        public final Map<Integer, String> pageShells;
        public final Map<Integer, String> jsonpMap;
        public final String coverBase64;
        public final int totalPages;
        /** Pages whose source carries real text; used to verify the rendered PDF did not lose it. */
        public final Set<Integer> textPages = ConcurrentHashMap.newKeySet();
        /** Most pages one Chrome could print without nearing the memory limit (learned while building). */
        public volatile int memorySafePages = Integer.MAX_VALUE;

        public EmbedDocumentSession(String docId, String assetKey, String cookie, String headPart, String footPart,
                                    Map<Integer, String> pageShells, Map<Integer, String> jsonpMap,
                                    String coverBase64, int totalPages) {
            this.docId = docId;
            this.assetKey = assetKey;
            this.cookie = cookie;
            this.headPart = headPart;
            this.footPart = footPart;
            this.pageShells = pageShells;
            this.jsonpMap = jsonpMap;
            this.coverBase64 = coverBase64;
            this.totalPages = totalPages;
        }
    }

    public EmbedDocumentSession prepareEmbedSession(String docId, String cookie, String initialAssetKey, int totalPages) {
        try {
            String embedUrl = "https://www.scribd.com/embeds/" + docId + "/content";
            HttpRequest req = buildRequest(embedUrl, cookie, Duration.ofSeconds(12));
            HttpResponse<String> resp = sendWithDeadline(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) return null;

            String rawHtml = MojibakeFixer.fix(resp.body());
            if (!rawHtml.contains("outer_page") && !rawHtml.contains("document_scroller")) {
                return null;
            }

            // Discover assetKey from rawHtml
            String assetKey = initialAssetKey;
            if (assetKey == null || assetKey.isBlank()) {
                Matcher mAk = Pattern.compile("html\\.scribd(?:assets)?\\.com/([a-zA-Z0-9]+)/").matcher(rawHtml);
                if (mAk.find()) {
                    assetKey = mAk.group(1);
                }
            }

            // Map all lazy-loaded JSONP page chunks (pageNum -> hash) from rawHtml BEFORE stripping any script tags!
            Map<Integer, String> jsonpMap = new HashMap<>();
            Matcher mJsonp = Pattern.compile("pages/(\\d+)-([a-zA-Z0-9]+)\\.jsonp").matcher(rawHtml);
            while (mJsonp.find()) {
                jsonpMap.put(Integer.parseInt(mJsonp.group(1)), mJsonp.group(2));
            }
            log.info("Prepared embed session for doc {}: found {} jsonp pages, assetKey: {}", docId, jsonpMap.size(), assetKey);

            // Inlined Cover image on page 1 as base64 (fast substring scan, zero regex backtracking)
            String coverBase64 = null;
            String p1Snippet = null;
            int p1Idx = rawHtml.indexOf("outer_page_1");
            if (p1Idx != -1) {
                int p1End = rawHtml.indexOf("outer_page_2", p1Idx);
                p1Snippet = (p1End != -1) ? rawHtml.substring(p1Idx, p1End) : rawHtml.substring(p1Idx, Math.min(rawHtml.length(), p1Idx + 4000));
                Matcher mCover = Pattern.compile("orig=[\"'](https?://[^\"']+)[\"']").matcher(p1Snippet);
                if (mCover.find()) {
                    String coverUrl = mCover.group(1).replace("http://html.scribd.com", "https://html.scribdassets.com");
                    try {
                        HttpRequest creq = buildRequest(coverUrl, cookie, Duration.ofSeconds(6));
                        HttpResponse<byte[]> cresp = sendWithDeadline(creq, HttpResponse.BodyHandlers.ofByteArray());
                        if (cresp.statusCode() == 200) {
                            coverBase64 = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(maybeGunzip(cresp.body()));
                        }
                    } catch (Exception ignored) {}
                }
            }

            // Discover and declare only the embedded Scribd fonts actually used in the document (from rawHtml)
            Set<Integer> allFontIds = new TreeSet<>();
            Matcher ffMatcher = Pattern.compile("\\bff(\\d+)\\b").matcher(rawHtml);
            while (ffMatcher.find()) {
                allFontIds.add(Integer.parseInt(ffMatcher.group(1)));
            }

            // Universal cleanup of external assets for clean page shells and head
            String html = rawHtml;
            html = html.replaceAll("<script[\\s\\S]*?</script>", "");
            html = html.replaceAll("<iframe[\\s\\S]*?</iframe>", "");
            html = html.replaceAll("<iframe[^>]*>", "");
            html = html.replaceAll("<noscript[\\s\\S]*?</noscript>", "");
            html = html.replaceAll("<link[^>]*>", "");
            html = html.replaceAll("<meta[^>]*>", "");
            html = html.replaceAll("opacity:\\s*0\\.01", "opacity: 1");
            html = html.replaceAll("opacity:0\\.01", "opacity: 1");

            StringBuilder fontCss = new StringBuilder();
            if (assetKey != null && !allFontIds.isEmpty()) {
                final String finalAssetKey = assetKey;
                Map<Integer, String> fontBase64Map = new ConcurrentHashMap<>();
                List<CompletableFuture<Void>> fontFuts = new ArrayList<>();

                for (int fid : allFontIds) {
                    String cacheKey = finalAssetKey + "_" + fid;
                    if (fontBase64Cache.containsKey(cacheKey)) {
                        fontBase64Map.put(fid, fontBase64Cache.get(cacheKey));
                    } else {
                        fontFuts.add(CompletableFuture.runAsync(() -> {
                            String fCode = String.format("%04d", fid);
                            String fontUrl = "https://html.scribdassets.com/" + finalAssetKey + "/fonts/" + fCode + ".woff2";
                            try {
                                HttpRequest freq = buildRequest(fontUrl, cookie, Duration.ofSeconds(6));
                                HttpResponse<byte[]> fresp = sendWithDeadline(freq, HttpResponse.BodyHandlers.ofByteArray());
                                if (fresp.statusCode() == 200) {
                                    // Scribd serves fonts gzip-compressed and HttpClient does not auto-decompress.
                                    String b64 = Base64.getEncoder().encodeToString(maybeGunzip(fresp.body()));
                                    fontBase64Map.put(fid, b64);
                                    fontBase64Cache.put(cacheKey, b64);
                                }
                            } catch (Exception ignored) {}
                        }, downloadExecutor));
                    }
                }

                if (!fontFuts.isEmpty()) {
                    CompletableFuture.allOf(fontFuts.toArray(new CompletableFuture[0])).join();
                }

                // Older documents have no woff2 fonts (Scribd answers 403); their viewer loads the fonts from
                // one "ttfs.css" file instead. Without the font the deliberately scrambled text shows as is.
                List<Integer> missingFonts = new ArrayList<>();
                for (int fid : allFontIds) if (!fontBase64Map.containsKey(fid)) missingFonts.add(fid);
                if (!missingFonts.isEmpty()) {
                    fetchTtfFonts(finalAssetKey, cookie, missingFonts).forEach((fid, b64) -> {
                        fontBase64Map.put(fid, TTF_PREFIX + b64);
                        fontBase64Cache.put(finalAssetKey + "_" + fid, TTF_PREFIX + b64);
                    });
                    for (int fid : missingFonts) {
                        if (!fontBase64Map.containsKey(fid)) log.warn("Font ff{} of asset {} could not be loaded (woff2 and ttfs.css)", fid, finalAssetKey);
                    }
                }

                for (int fid : allFontIds) {
                    String b64 = fontBase64Map.get(fid);
                    if (b64 == null) continue; // a link Scribd refuses would not help; that text falls back to a system font
                    boolean ttf = b64.startsWith(TTF_PREFIX);
                    String srcVal = ttf ? "data:font/ttf;base64," + b64.substring(TTF_PREFIX.length()) : "data:font/woff2;base64," + b64;
                    fontCss.append("@font-face {\n")
                            .append("    font-family: 'ff").append(fid).append("';\n")
                            .append("    src: url('").append(srcVal).append("') format('").append(ttf ? "truetype" : "woff2").append("');\n")
                            .append("    font-display: swap;\n")
                            .append("}\n")
                            .append(".ff").append(fid).append(", div.ff").append(fid).append(", span.ff").append(fid).append(" {\n")
                            .append("    font-family: 'ff").append(fid).append("' !important;\n")
                            .append("}\n");
                }
            }


            // Auto-detect native document dimensions
            int nativeW = 902;
            int nativeH = 1167;
            if (p1Snippet != null) {
                Matcher dimMatcher = Pattern.compile("width:\\s*(\\d+)px;\\s*height:\\s*(\\d+)px").matcher(p1Snippet);
                if (dimMatcher.find()) {
                    nativeW = Integer.parseInt(dimMatcher.group(1));
                    nativeH = Integer.parseInt(dimMatcher.group(2));
                }
            }

            int docW = nativeW;
            int docH = nativeH;
            if (nativeH > nativeW * 2.0 || nativeH < 100 || nativeW < 100) {
                docW = 794;
                docH = 1122;
            }

            String printRules = "<style>\n" +
                    fontCss.toString() + "\n" +
                    "@page { size: " + docW + "px " + docH + "px; margin: 0; }\n" +
                    "html, body { margin: 0 !important; padding: 0 !important; background: #fff !important; width: 100% !important; }\n" +
                    "header, footer, nav, .toolbar, .toolbar_container, .document_toolbar, \n" +
                    ".embed_header, .mobile_header, .bottom_bar, .action_bar, .share_btn, \n" +
                    ".between_page_ads, .page_missing_explanation_view, .upgrade_button, \n" +
                    ".page_blur, .blur, .promo_wrapper, .mobile_overlay, .toolbar_drop { \n" +
                    "    display: none !important; \n" +
                    "    visibility: hidden !important; \n" +
                    "}\n" +
                    ".auto__embeds_new_show, .document_scroller, .document_container, .outer_page_container { \n" +
                    "    height: auto !important; \n" +
                    "    max-height: none !important; \n" +
                    "    overflow: visible !important; \n" +
                    "    position: static !important; \n" +
                    "    display: block !important; \n" +
                    "    margin: 0 !important; \n" +
                    "    padding: 0 !important; \n" +
                    "}\n" +
                    ".outer_page { \n" +
                    "    page-break-after: always !important; \n" +
                    "    break-after: page !important; \n" +
                    "    page-break-inside: avoid !important; \n" +
                    "    break-inside: avoid !important; \n" +
                    "    display: block !important; \n" +
                    "    position: relative !important; \n" +
                    "    width: " + docW + "px !important; \n" +
                    "    height: " + docH + "px !important; \n" +
                    "    margin: 0 auto !important; \n" +
                    "    overflow: hidden !important; \n" +
                    "    contain: none !important; \n" +
                    "    border: none !important; \n" +
                    "}\n" +
                    ".outer_page:last-child, .outer_page:last-of-type { \n" +
                    "    page-break-after: auto !important; \n" +
                    "    break-after: auto !important; \n" +
                    "}\n" +
                    ".newpage { \n" +
                    "    position: absolute !important; \n" +
                    "    left: 0 !important; \n" +
                    "    top: 0 !important; \n" +
                    "    width: " + docW + "px !important; \n" +
                    "    height: " + docH + "px !important; \n" +
                    "    display: block !important; \n" +
                    "    transform: none !important; \n" +
                    "}\n" +
                    ".text_layer { \n" +
                    "    position: absolute !important; \n" +
                    "    left: 0 !important; \n" +
                    "    top: 0 !important; \n" +
                    "    width: " + docW + "px !important; \n" +
                    "    height: " + docH + "px !important; \n" +
                    "    z-index: 2 !important; \n" +
                    "    transform: none !important; \n" +
                    "    zoom: 0.2 !important; \n" +
                    "}\n" +
                    ".text_layer div, .text_layer span { \n" +
                    "    white-space: nowrap !important; \n" +
                    "    line-height: 1 !important; \n" +
                    "    opacity: 1 !important; \n" +
                    "}\n" +
                    ".text_layer span.a, .text_layer span.g { \n" +
                    "    position: absolute !important; \n" +
                    "}\n" +
                    ".absimg { position: absolute !important; display: block !important; z-index: 1 !important; }\n" +
                    ".outer_page.blurred_page { filter: none !important; }\n" +
                    ".outer_page.blurred_page .text_layer { text-shadow: none !important; }\n" +
                    "</style>\n";

            int pContIdx = html.indexOf("class=\"outer_page_container\"");
            if (pContIdx == -1) pContIdx = html.indexOf("outer_page_container");
            int scrollerTagEnd = (pContIdx != -1) ? html.indexOf(">", pContIdx) : -1;
            String headPart;
            if (scrollerTagEnd != -1) {
                headPart = html.substring(0, scrollerTagEnd + 1);
            } else {
                headPart = "<!DOCTYPE html><html><head><meta charset=\"utf-8\"></head><body><div class=\"document_scroller\"><div class=\"outer_page_container\">";
            }
            if (headPart.contains("</head>")) {
                headPart = headPart.replace("</head>", printRules + "</head>");
            } else {
                headPart = printRules + headPart;
            }
            // All <meta> tags were stripped above (including charset); re-declare UTF-8 at the top of <head>.
            headPart = headPart.replaceFirst("(?i)<head(\\s[^>]*)?>", "<head$1><meta charset=\"utf-8\">");
            String footPart = "\n</div></div></div></div></body></html>";

            Map<Integer, String> pageShells = new HashMap<>();
            Matcher pMatcher = Pattern.compile("<div[^>]*id=[\"']outer_page_(\\d+)[\"'][^>]*>").matcher(html);
            List<int[]> blockIndices = new ArrayList<>();
            while (pMatcher.find()) {
                blockIndices.add(new int[]{Integer.parseInt(pMatcher.group(1)), pMatcher.start()});
            }

            for (int i = 0; i < blockIndices.size(); i++) {
                int pn = blockIndices.get(i)[0];
                int startIdx = blockIndices.get(i)[1];
                int endIdx = (i + 1 < blockIndices.size()) ? blockIndices.get(i + 1)[1] : html.length();
                if (endIdx > startIdx && endIdx <= html.length()) {
                    pageShells.put(pn, html.substring(startIdx, endIdx));
                }
            }

            return new EmbedDocumentSession(docId, assetKey, cookie, headPart, footPart, pageShells, jsonpMap, coverBase64, totalPages);
        } catch (Exception e) {
            log.warn("Failed to prepare embed session for doc {}: {}", docId, e.getMessage());
            return null;
        }
    }

    private static final Pattern STYLE_TOP = Pattern.compile("top:\\s*(-?\\d+)px");
    private static final Pattern STYLE_LEFT = Pattern.compile("left:\\s*(-?\\d+)px");

    /**
     * Extracts the text of every page from Scribd's embed text layers (including lazily loaded JSONP pages),
     * grouping positioned text runs that share a baseline into lines. Falls back to the partial text found
     * during metadata extraction if the embed session cannot be prepared.
     */
    private List<List<String>> extractFullText(String docId, String cookie, DocInfo docInfo) {
        int pageCount = Math.max(1, docInfo.getPageCount());
        List<List<String>> fallback = docInfo.getPerPageText() != null ? docInfo.getPerPageText() : new ArrayList<>();
        EmbedDocumentSession session = prepareEmbedSession(docId, cookie, docInfo.getAssetKey(), pageCount);
        if (session == null) {
            return fallback;
        }
        List<List<String>> pages = new ArrayList<>();
        int chunk = 25;
        for (int start = 1; start <= pageCount; start += chunk) {
            int end = Math.min(pageCount, start + chunk - 1);
            int pct = 10 + (int) (85.0 * end / pageCount);
            updateProgress(docId, "rendering", end, pageCount, pct, "Extracting text " + end + "/" + pageCount + " pages...");
            String html = buildChunkHtmlOnDemand(session, start, end);
            org.jsoup.nodes.Document parsed = (html != null) ? org.jsoup.Jsoup.parse(html) : null;
            for (int p = start; p <= end; p++) {
                org.jsoup.nodes.Element page = (parsed != null) ? parsed.getElementById("outer_page_" + p) : null;
                pages.add(page != null ? pageLines(page) : new ArrayList<>());
            }
        }
        boolean anyText = pages.stream().anyMatch(l -> !l.isEmpty());
        return anyText ? pages : fallback;
    }

    private static List<String> pageLines(org.jsoup.nodes.Element page) {
        // top -> (left -> text); Scribd places each run absolutely, runs on one line share (almost) the same top
        TreeMap<Integer, TreeMap<Integer, String>> rows = new TreeMap<>();
        for (org.jsoup.nodes.Element span : page.select(".text_layer span.a")) {
            String style = span.attr("style");
            Matcher mt = STYLE_TOP.matcher(style);
            Matcher ml = STYLE_LEFT.matcher(style);
            Integer ownTop = mt.find() ? Integer.parseInt(mt.group(1)) : null;
            if (ownTop == null) {
                // Runs grouped in <span class=g style="top:..."> inherit the line position from that group.
                org.jsoup.nodes.Element group = span.parents().stream()
                        .filter(el -> el.hasClass("g")).findFirst().orElse(null);
                if (group != null) {
                    Matcher gt = STYLE_TOP.matcher(group.attr("style"));
                    if (gt.find()) ownTop = Integer.parseInt(gt.group(1));
                }
            }
            int top = (ownTop != null) ? ownTop : 0;
            int left = ml.find() ? Integer.parseInt(ml.group(1)) : 0;
            Integer rowKey = rows.floorKey(top);
            if (rowKey == null || top - rowKey > 40) {
                Integer above = rows.ceilingKey(top);
                rowKey = (above != null && above - top <= 40) ? above : top;
            }
            rows.computeIfAbsent(rowKey, k -> new TreeMap<>()).merge(left, span.wholeText(), String::concat);
        }
        List<String> lines = new ArrayList<>();
        for (TreeMap<Integer, String> row : rows.values()) {
            String line = String.join("", row.values())
                    .replaceAll("[\\uE000-\\uF8FF]", "")   // private-use glyph codes from Scribd's subset fonts
                    .replace(' ', ' ')
                    .replaceAll("\\s+", " ")
                    .trim();
            if (!line.isEmpty()) {
                lines.add(line);
            }
        }
        return lines;
    }

    public String buildChunkHtmlOnDemand(EmbedDocumentSession session, int startP, int endP) {
        try {
            // 1. Fetch only the JSONP pages needed for this specific chunk (at most 10 pages)
            Map<Integer, String> chunkJsonps = new ConcurrentHashMap<>();
            // Self-healing fetch: a page whose content never arrives would render blank, so missing pages
            // are retried in rounds with a growing pause, and the chunk fails loudly if any stay missing.
            for (int round = 0; round < 4; round++) {
            List<CompletableFuture<Void>> futs = new ArrayList<>();
            if (round > 0) {
                try { Thread.sleep(1500L * round); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            }

            for (int p = startP; p <= endP; p++) {
                final int pageNum = p;
                final String hashVal = session.jsonpMap.get(p);
                if (hashVal != null && session.assetKey != null && !chunkJsonps.containsKey(p)) {
                    futs.add(CompletableFuture.runAsync(() -> {
                        for (String domain : Arrays.asList("html.scribdassets.com", "html.scribd.com")) {
                            for (int attempt = 0; attempt < 2; attempt++) {
                                try {
                                    String u = "https://" + domain + "/" + session.assetKey + "/pages/" + pageNum + "-" + hashVal + ".jsonp";
                                    HttpRequest jreq = buildRequest(u, session.cookie, Duration.ofSeconds(8));
                                    HttpResponse<byte[]> jresp = sendWithDeadline(jreq, HttpResponse.BodyHandlers.ofByteArray());
                                    if (jresp.statusCode() == 200) {
                                        byte[] raw = jresp.body();
                                        String dec;
                                        if (raw.length > 2 && (raw[0] & 0xFF) == 0x1f && (raw[1] & 0xFF) == 0x8b) {
                                            try (GZIPInputStream gzin = new GZIPInputStream(new ByteArrayInputStream(raw))) {
                                                dec = new String(gzin.readAllBytes(), StandardCharsets.UTF_8);
                                            }
                                        } else {
                                            dec = new String(raw, StandardCharsets.UTF_8);
                                        }

                                        Matcher cbMatcher = Pattern.compile("window\\.page\\d+_callback\\(\\s*(\\[[\\s\\S]*\\])\\s*\\)").matcher(dec);
                                        if (cbMatcher.find()) {
                                            JsonNode arr = objectMapper.readTree(cbMatcher.group(1));
                                            if (arr.isArray() && arr.size() > 0) {
                                                String content = MojibakeFixer.fix(arr.get(0).asText());
                                                content = content.replaceAll("orig=[\"']http://", "src=\"https://")
                                                                 .replaceAll("orig=[\"']https://", "src=\"https://")
                                                                 .replaceAll("orig=[\"']//", "src=\"https://")
                                                                 .replace("html.scribd.com", "html.scribdassets.com");
                                                chunkJsonps.put(pageNum, content);
                                                return;
                                            }
                                        }
                                    } else {
                                        log.warn("JSONP fetch page {} returned HTTP {}", pageNum, jresp.statusCode());
                                    }
                                } catch (Exception ignored) {}
                            }
                        }
                    }, downloadExecutor));
                }
            }

            if (futs.isEmpty()) {
                break;
            }
            CompletableFuture.allOf(futs.toArray(new CompletableFuture[0])).join();
            }

            for (int p = startP; p <= endP; p++) {
                if (session.jsonpMap.get(p) != null && session.assetKey != null && !chunkJsonps.containsKey(p)) {
                    log.warn("Page {} of doc {} could not be fetched after retries; failing chunk {}-{}", p, session.docId, startP, endP);
                    return null;
                }
            }

            // 2. Assemble ONLY the pages of this chunk
            StringBuilder chunkBody = new StringBuilder();
            for (int p = startP; p <= endP; p++) {
                String shell = session.pageShells.get(p);
                if (shell != null) {
                    if (p == 1 && session.coverBase64 != null) {
                        shell = shell.replaceFirst("orig=[\"'][^\"']+[\"']", "src=\"" + session.coverBase64 + "\"");
                    }
                    if (chunkJsonps.containsKey(p)) {
                        int tagEnd = shell.indexOf(">");
                        if (tagEnd != -1) {
                            shell = shell.substring(0, tagEnd + 1) + "\n" + chunkJsonps.get(p) + "\n" + shell.substring(tagEnd + 1);
                        }
                    }
                    // Pages inlined in the embed HTML (not lazy JSONP) still carry their images in orig="..."
                    // which Scribd's (stripped) JS would normally swap into src. Do it here so backgrounds render.
                    shell = shell.replaceAll("orig=[\"']http://", "src=\"https://")
                                 .replaceAll("orig=[\"']https://", "src=\"https://")
                                 .replaceAll("orig=[\"']//", "src=\"https://")
                                 .replace("html.scribd.com", "html.scribdassets.com");
                    if (hasRealText(shell)) {
                        session.textPages.add(p);
                    }
                    chunkBody.append(shell).append("\n");
                }
            }

            return session.headPart + "\n" + chunkBody.toString() + session.footPart;
        } catch (Exception e) {
            log.warn("Failed to build chunk HTML for doc {} (pages {}-{}): {}", session.docId, startP, endP, e.getMessage());
            return null;
        }
    }

    private static final Pattern TEXT_RUN = Pattern.compile("<span[^>]*class=[\"']a[\"'][^>]*>([^<]+)<");

    /** True when the page HTML has at least a few visible text characters in Scribd's text runs. */
    static boolean hasRealText(String pageHtml) {
        Matcher m = TEXT_RUN.matcher(pageHtml);
        int chars = 0;
        while (m.find()) {
            chars += m.group(1).replace("&nbsp;", "").replaceAll("\\s+", "").length();
            if (chars >= 20) return true;
        }
        return false;
    }

    /** Decompresses the body when it starts with the gzip magic bytes; otherwise returns it unchanged. */
    private static byte[] maybeGunzip(byte[] raw) {
        if (raw != null && raw.length > 2 && (raw[0] & 0xFF) == 0x1f && (raw[1] & 0xFF) == 0x8b) {
            try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(raw))) {
                return gz.readAllBytes();
            } catch (IOException e) {
                log.warn("Failed to gunzip response body: {}", e.getMessage());
            }
        }
        return raw;
    }

    /**
     * HttpClient.send with a hard deadline. When a host never accepts the connection, two concurrent
     * requests to it can wait on the same pending HTTP/2 connection and ignore the request timeout,
     * which left downloads stuck for minutes. This cancels the request once timeout + 5 s have passed
     * and reports it as an HttpTimeoutException (an IOException, i.e. a network failure).
     */
    private <T> HttpResponse<T> sendWithDeadline(HttpRequest req, HttpResponse.BodyHandler<T> handler) throws IOException {
        long deadlineMs = req.timeout().map(Duration::toMillis).orElse(30_000L) + 5_000L;
        CompletableFuture<HttpResponse<T>> future = httpClient.sendAsync(req, handler);
        try {
            return future.get(deadlineMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new java.net.http.HttpTimeoutException("No response from " + req.uri().getHost() + " within " + deadlineMs + " ms");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) throw io;
            throw new IOException(cause);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new java.io.InterruptedIOException("Request to " + req.uri().getHost() + " interrupted");
        }
    }

    private HttpRequest buildRequest(String url, String cookie, Duration timeout) {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("User-Agent", DEFAULT_USER_AGENT)
                .header("Accept", "*/*")
                .header("Referer", "https://www.scribd.com/")
                .timeout(timeout);

        if (cookie != null && !cookie.isBlank()) {
            builder.header("Cookie", cookie);
        }
        return builder.build();
    }
}
