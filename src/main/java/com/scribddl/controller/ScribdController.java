package com.scribddl.controller;

import com.scribddl.model.DocInfo;
import com.scribddl.model.ProgressInfo;
import com.scribddl.service.DownloadQueue;
import com.scribddl.service.HeadlessBrowserService;
import com.scribddl.service.ScribdService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.File;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
public class ScribdController {

    private final ScribdService scribdService;
    private final HeadlessBrowserService headlessBrowserService;
    private final DownloadQueue downloadQueue;

    /** /api/diag shows server internals, so it is off unless DIAG_ENABLED=true. */
    @Value("${scribd.diag.enabled:false}")
    private boolean diagEnabled;

    public ScribdController(ScribdService scribdService, HeadlessBrowserService headlessBrowserService,
                            DownloadQueue downloadQueue) {
        this.scribdService = scribdService;
        this.headlessBrowserService = headlessBrowserService;
        this.downloadQueue = downloadQueue;
    }

    @GetMapping("/")
    public Map<String, Object> root() {
        return Map.of("service", "scribd-downloader-api", "status", "ok");
    }

    /** Liveness check for the host (Render health check, uptime monitors) and the frontend's wake-up ping. */
    @GetMapping("/api/health")
    public Map<String, Object> health() {
        // Browser state is shown so PDF problems on a host without log access can be diagnosed.
        // It holds no secrets: the outcome of the last Chrome run and the start of its output.
        String last = headlessBrowserService.getLastExecutionLog();
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("status", "ok");
        map.put("browser_available", headlessBrowserService.isDetected());
        map.put("last_render", last == null ? "none" : last.substring(0, Math.min(last.length(), 1500)));
        map.put("last_build_timings", scribdService.lastBuildTimings());
        map.put("memory", com.scribddl.util.MemoryGuard.report());
        map.put("persistent_chrome", scribdService.persistentChromeReport());
        map.put("last_compression", com.scribddl.util.ImageCompressor.lastResult);
        return map;
    }

    @GetMapping("/api/diag")
    public ResponseEntity<Map<String, Object>> getDiagnostics() {
        if (!diagEnabled) {
            return ResponseEntity.notFound().build();
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("os_name", System.getProperty("os.name"));
        map.put("os_arch", System.getProperty("os.arch"));
        Runtime rt = Runtime.getRuntime();
        map.put("jvm_max_memory_mb", rt.maxMemory() / (1024 * 1024));
        map.put("jvm_total_memory_mb", rt.totalMemory() / (1024 * 1024));
        map.put("jvm_free_memory_mb", rt.freeMemory() / (1024 * 1024));
        map.put("downloads_max_concurrent", downloadQueue.maxConcurrent());
        map.put("downloads_waiting", downloadQueue.waiting());
        map.put("browser_available", headlessBrowserService.isAvailable());
        map.put("browser_path", headlessBrowserService.getBrowserPath());
        map.put("browser_version", headlessBrowserService.testBrowserVersion());
        map.put("last_browser_execution", headlessBrowserService.getLastExecutionLog());
        return ResponseEntity.ok(map);
    }

    @GetMapping("/api/scribd")
    public ResponseEntity<?> getScribdInfo(
            @RequestParam("url") String url,
            @RequestParam(value = "cookie", required = false) String cookie,
            @RequestParam(value = "prepare", required = false) String prepare) {
        if (url == null || url.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "error", "Missing url parameter"));
        }

        try {
            DocInfo info = scribdService.extractDocInfo(url.trim(), cookie);
            if ("pdf".equalsIgnoreCase(prepare) && (cookie == null || cookie.isBlank())) {
                scribdService.prebuildPdfAsync(url.trim(), info);
            }
            return ResponseEntity.ok(info);
        } catch (Exception e) {
            String msg = (e.getMessage() != null) ? e.getMessage() : e.getClass().getSimpleName();
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("success", false, "error", msg));
        }
    }

    @GetMapping("/api/progress")
    public ResponseEntity<ProgressInfo> getProgress(@RequestParam("doc_id") String docId) {
        if (docId == null || docId.isBlank()) {
            return ResponseEntity.ok(new ProgressInfo("idle", 0, 1, 0, "Ready"));
        }
        return ResponseEntity.ok(scribdService.getProgress(docId.trim()));
    }

    /**
     * Starts building a file in the background (start=1) or tells how it is going:
     * {"state": started|running|ready|missing|failed, "error": ..., "status": ...}.
     * When ready, the file is fetched with /api/download?via=build.
     */
    @GetMapping("/api/build")
    public ResponseEntity<?> build(
            @RequestParam("url") String url,
            @RequestParam(value = "format", defaultValue = "pdf") String format,
            @RequestParam(value = "start", defaultValue = "0") String start) {
        if (url == null || url.isBlank()) {
            return ResponseEntity.badRequest().body("Missing url parameter");
        }
        try {
            ScribdService.BuildState s = scribdService.buildStatus(url.trim(), format, "1".equals(start));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("state", s.state());
            if (s.error() != null) {
                body.put("error", s.error());
                body.put("status", s.status());
            }
            return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(body);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(e.getMessage());
        }
    }

    @GetMapping("/api/download")
    public ResponseEntity<?> downloadDocument(
            @RequestParam("url") String url,
            @RequestParam(value = "format", defaultValue = "pdf") String format,
            @RequestParam(value = "cookie", required = false) String cookie,
            @RequestParam(value = "via", required = false) String via) {
        if (url == null || url.isBlank()) {
            return ResponseEntity.badRequest().body("Missing url parameter");
        }
        // Fetching what /api/build made: only a finished file (this request is not rate-limited).
        if ("build".equals(via) && !scribdService.isFileReady(url.trim(), format)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body("NOT_READY: the file is not built yet");
        }

        try {
            String fmt = (format != null ? format.trim().toLowerCase() : "pdf");
            ScribdService.DownloadResult result = scribdService.downloadDocument(url.trim(), fmt, cookie);
            File file = result.file();
            if (!file.exists()) {
                return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body("Generated file missing");
            }

            Resource resource = new FileSystemResource(file);
            DocInfo docInfo = result.info();
            String safeTitle = (docInfo != null && docInfo.getSafeTitle() != null)
                    ? docInfo.getSafeTitle()
                    : "document_" + file.getName();

            String filename = scribdService.brandedFileName(safeTitle, fmt);
            String encodedFn = URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20");

            MediaType mediaType;
            if ("pdf".equals(fmt)) {
                mediaType = MediaType.APPLICATION_PDF;
            } else if ("docx".equals(fmt)) {
                mediaType = MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.wordprocessingml.document");
            } else {
                mediaType = MediaType.TEXT_PLAIN;
            }

            return ResponseEntity.ok()
                    .contentType(mediaType)
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"; filename*=UTF-8''" + encodedFn)
                    .contentLength(file.length())
                    .body(resource);

        } catch (DownloadQueue.BusyException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .header(HttpHeaders.RETRY_AFTER, "120")
                    .body(DownloadQueue.SERVER_BUSY + ": " + e.getMessage());
        } catch (Exception e) {
            String msg = String.valueOf(e.getMessage());
            if (msg.startsWith(ScribdService.DOC_BLOCKED)) {
                return ResponseEntity.status(HttpStatus.UNAVAILABLE_FOR_LEGAL_REASONS).body(msg);
            }
            if (msg.startsWith(ScribdService.TOO_LARGE_FOR_PDF)) {
                return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(msg);
            }
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body("Document download failed: " + e.getMessage());
        }
    }
}
