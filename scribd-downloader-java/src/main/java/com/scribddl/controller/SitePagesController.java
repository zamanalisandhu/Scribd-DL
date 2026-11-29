package com.scribddl.controller;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Serves the pages that contain absolute links (canonical, Open Graph, JSON-LD, sitemap, robots.txt)
 * with the {@code __SITE_URL__} placeholder filled in. The address comes from {@code SITE_URL} when set
 * (e.g. https://scribddl.com), otherwise from the address the visitor used (e.g. http://localhost:8080),
 * so the site works on any host without hard-coded URLs.
 */
@RestController
public class SitePagesController {

    static final String PLACEHOLDER = "__SITE_URL__";

    private final String configuredSiteUrl;
    private final Map<String, String> templates = new ConcurrentHashMap<>();

    public SitePagesController(@Value("${scribd.site.url:}") String siteUrl) {
        this.configuredSiteUrl = siteUrl.trim().replaceAll("/+$", "");
    }

    @GetMapping({"/", "/index.html"})
    public ResponseEntity<String> index(HttpServletRequest request) throws IOException {
        return page("index.html", MediaType.TEXT_HTML, request);
    }

    @GetMapping("/privacy.html")
    public ResponseEntity<String> privacy(HttpServletRequest request) throws IOException {
        return page("privacy.html", MediaType.TEXT_HTML, request);
    }

    @GetMapping("/terms.html")
    public ResponseEntity<String> terms(HttpServletRequest request) throws IOException {
        return page("terms.html", MediaType.TEXT_HTML, request);
    }

    @GetMapping("/robots.txt")
    public ResponseEntity<String> robots(HttpServletRequest request) throws IOException {
        return page("robots.txt", MediaType.TEXT_PLAIN, request);
    }

    @GetMapping("/sitemap.xml")
    public ResponseEntity<String> sitemap(HttpServletRequest request) throws IOException {
        return page("sitemap.xml", MediaType.APPLICATION_XML, request);
    }

    /** The public base address, without a trailing slash. */
    String siteUrl(HttpServletRequest request) {
        if (!configuredSiteUrl.isEmpty()) {
            return configuredSiteUrl;
        }
        return ServletUriComponentsBuilder.fromContextPath(request).build().toUriString().replaceAll("/+$", "");
    }

    private ResponseEntity<String> page(String name, MediaType type, HttpServletRequest request) throws IOException {
        String body = template(name).replace(PLACEHOLDER, siteUrl(request));
        return ResponseEntity.ok()
                .contentType(new MediaType(type, StandardCharsets.UTF_8))
                .cacheControl(CacheControl.noCache())
                .body(body);
    }

    private String template(String name) throws IOException {
        String cached = templates.get(name);
        if (cached != null) {
            return cached;
        }
        try (InputStream in = new ClassPathResource("static/" + name).getInputStream()) {
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            templates.put(name, text);
            return text;
        }
    }
}
