package com.scribddl.service;

import com.scribddl.util.DocxWriter;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState;
import org.apache.pdfbox.pdmodel.interactive.action.PDActionURI;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDBorderStyleDictionary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.awt.Color;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Adds the site's branding to every generated file:
 * <ul>
 *   <li>PDF: a small logo + "Downloaded from ..." badge with a clickable link in the corner of every page,
 *       a branded last page, and Creator/Producer/Subject metadata.</li>
 *   <li>TXT / DOC: a branded header and footer line.</li>
 *   <li>File name: "Title - ScribdDL.pdf".</li>
 * </ul>
 * Branding is idempotent (already-branded files are detected and skipped), so cached files can be passed
 * through it on every request.
 */
@Service
public class BrandingService {
    private static final Logger log = LoggerFactory.getLogger(BrandingService.class);

    private static final String BRANDED_KEY = "BrandedBy";
    private static final Color BRAND_BLUE = new Color(0x25, 0x63, 0xEB);
    private static final Color LOGO_BLUE = new Color(0x34, 0x55, 0xE8);
    private static final Color TEXT_DARK = new Color(0x0F, 0x17, 0x2A);
    private static final Color TEXT_MUTED = new Color(0x64, 0x74, 0x8B);

    private final boolean enabled;
    private final String name;
    private final String tagline;
    private final String url;
    private final String host;
    private final ConcurrentHashMap<String, Object> fileLocks = new ConcurrentHashMap<>();

    public BrandingService(@Value("${scribd.brand.enabled:true}") boolean enabled,
                           @Value("${scribd.brand.name:ScribdDL}") String name,
                           @Value("${scribd.brand.tagline:Free Downloader}") String tagline,
                           @Value("${scribd.brand.url:https://scribd-dl.onrender.com}") String url) {
        this.enabled = enabled;
        this.name = name.trim();
        this.tagline = tagline.trim();
        this.url = url.trim();
        this.host = this.url.replaceFirst("^https?://", "").replaceAll("/+$", "");
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** "My_Book" + "pdf" becomes "My_Book - ScribdDL.pdf". */
    public String brandedFileName(String baseName, String format) {
        String base = (baseName == null || baseName.isBlank()) ? "Document" : baseName;
        return enabled ? base + " - " + name + "." + format : base + "." + format;
    }

    /** Brands the file in place. Never throws: on failure the file is left as it was. */
    public void apply(File file, String format, String title) {
        if (!enabled || file == null || !file.exists() || file.length() == 0) {
            return;
        }
        Object lock = fileLocks.computeIfAbsent(file.getAbsolutePath(), k -> new Object());
        synchronized (lock) {
            try {
                switch (format) {
                    case "pdf" -> brandPdf(file, title);
                    case "txt" -> brandTxt(file);
                    case "docx" -> brandDoc(file);
                    default -> { }
                }
            } catch (Exception e) {
                log.warn("Branding failed for {} ({}): {}", file.getName(), format, e.getMessage());
            }
        }
    }

    // ---------------------------------------------------------------- PDF

    private void brandPdf(File file, String title) throws IOException {
        Path tmp = Files.createTempFile(file.toPath().toAbsolutePath().getParent(), "brand_", ".pdf");
        try {
            try (PDDocument doc = Loader.loadPDF(file, IOUtils.createTempFileOnlyStreamCache())) {
                PDDocumentInformation info = doc.getDocumentInformation();
                if (name.equals(info.getCustomMetadataValue(BRANDED_KEY))) {
                    return; // already branded (cache hit)
                }
                if (doc.getNumberOfPages() == 0) {
                    return;
                }

                PDFont bold = new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);
                PDFont regular = new PDType1Font(Standard14Fonts.FontName.HELVETICA);

                for (PDPage page : doc.getPages()) {
                    addPageBadge(doc, page, bold, regular);
                }
                PDRectangle lastBox = doc.getPage(doc.getNumberOfPages() - 1).getMediaBox();
                addEndPage(doc, new PDRectangle(lastBox.getWidth(), lastBox.getHeight()), bold, regular);

                if (title != null && !title.isBlank()) {
                    info.setTitle(title);
                }
                info.setCreator(name + " - " + tagline);
                info.setProducer(name + " (" + url + ")");
                info.setSubject("Downloaded with " + name + " - " + tagline + ": " + url);
                info.setKeywords(name + ", " + tagline + ", " + host);
                info.setCustomMetadataValue(BRANDED_KEY, name);

                // Incremental save appends only the new/changed objects (badges, links, end page, metadata)
                // instead of rewriting the whole file. A full rewrite of a 150+ page PDF spends minutes in
                // PDFBox's COSWriter object queue; the incremental update takes seconds.
                try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(tmp))) {
                    doc.saveIncremental(out);
                }
            }
            Files.move(tmp, file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** Small rounded badge in the bottom-right corner: [logo] Downloaded from ScribdDL · host (clickable). */
    private void addPageBadge(PDDocument doc, PDPage page, PDFont bold, PDFont regular) throws IOException {
        PDRectangle box = page.getCropBox();
        float f = Math.max(0.6f, Math.min(2.5f, Math.min(box.getWidth(), box.getHeight()) / 612f));

        float fontSize = 7f * f;
        float pad = 4f * f;
        float logoSize = 10f * f;
        float height = logoSize + 2 * 3f * f;
        String s1 = "Downloaded from ";
        String s2 = name;
        String s3 = "  ·  " + host;
        float textW = width(regular, s1, fontSize) + width(bold, s2, fontSize) + width(regular, s3, fontSize);
        float badgeW = pad + logoSize + 4f * f + textW + pad + 2f * f;

        float margin = 8f * f;
        float x = box.getUpperRightX() - margin - badgeW;
        float y = box.getLowerLeftY() + margin;

        try (PDPageContentStream cs = new PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true)) {
            PDExtendedGraphicsState translucent = new PDExtendedGraphicsState();
            translucent.setNonStrokingAlphaConstant(0.82f);
            translucent.setStrokingAlphaConstant(0.35f);
            cs.saveGraphicsState();
            cs.setGraphicsStateParameters(translucent);
            cs.setNonStrokingColor(Color.WHITE);
            cs.setStrokingColor(TEXT_MUTED);
            cs.setLineWidth(0.5f * f);
            roundedRect(cs, x, y, badgeW, height, height / 2f);
            cs.fillAndStroke();
            cs.restoreGraphicsState();

            drawLogo(cs, x + pad, y + (height - logoSize) / 2f, logoSize);

            float tx = x + pad + logoSize + 4f * f;
            float ty = y + (height - fontSize * 0.72f) / 2f;
            cs.beginText();
            cs.newLineAtOffset(tx, ty);
            cs.setFont(regular, fontSize);
            cs.setNonStrokingColor(TEXT_DARK);
            cs.showText(s1);
            cs.setFont(bold, fontSize);
            cs.setNonStrokingColor(BRAND_BLUE);
            cs.showText(s2);
            cs.setFont(regular, fontSize);
            cs.setNonStrokingColor(TEXT_MUTED);
            cs.showText(s3);
            cs.endText();
        }
        addLink(page, new PDRectangle(x, y, badgeW, height));
    }

    /** Extra last page: big logo, name, tagline, thank-you line and clickable site link. */
    private void addEndPage(PDDocument doc, PDRectangle size, PDFont bold, PDFont regular) throws IOException {
        PDPage page = new PDPage(size);
        doc.addPage(page);
        float w = size.getWidth();
        float h = size.getHeight();
        float cx = w / 2f;
        float u = w / 100f; // layout unit

        float logo = 16 * u;
        float logoY = h * 0.60f;
        float nameSize = 7.5f * u;
        float tagSize = 2.2f * u;
        float thanksSize = 3.4f * u;
        float bodySize = 2.4f * u;
        float urlSize = 3.4f * u;

        try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
            cs.setNonStrokingColor(Color.WHITE);
            cs.addRect(0, 0, w, h);
            cs.fill();

            drawLogo(cs, cx - logo / 2f, logoY, logo);

            // "Scribd" + "DL" with the last two letters in brand blue, like the site header
            String head = name.length() > 2 ? name.substring(0, name.length() - 2) : name;
            String tail = name.length() > 2 ? name.substring(name.length() - 2) : "";
            float nameW = width(bold, head, nameSize) + width(bold, tail, nameSize);
            float nameY = logoY - 4 * u - nameSize;
            cs.beginText();
            cs.newLineAtOffset(cx - nameW / 2f, nameY);
            cs.setFont(bold, nameSize);
            cs.setNonStrokingColor(TEXT_DARK);
            cs.showText(head);
            cs.setNonStrokingColor(BRAND_BLUE);
            cs.showText(tail);
            cs.endText();

            String tag = tagline.toUpperCase(Locale.ROOT);
            float spacing = 0.45f * u;
            float tagW = width(regular, tag, tagSize) + spacing * (tag.length() - 1);
            float tagY = nameY - 2.2f * u - tagSize;
            cs.beginText();
            cs.setCharacterSpacing(spacing);
            cs.newLineAtOffset(cx - tagW / 2f, tagY);
            cs.setFont(bold, tagSize);
            cs.setNonStrokingColor(TEXT_MUTED);
            cs.showText(tag);
            cs.setCharacterSpacing(0);
            cs.endText();

            float lineY = tagY - 5 * u;
            cs.setStrokingColor(new Color(0xE2, 0xE8, 0xF0));
            cs.setLineWidth(0.25f * u);
            cs.moveTo(cx - 18 * u, lineY);
            cs.lineTo(cx + 18 * u, lineY);
            cs.stroke();

            float thanksY = lineY - 6 * u - thanksSize;
            centered(cs, bold, thanksSize, TEXT_DARK, "Thank you for downloading!", cx, thanksY);
            float moreY = thanksY - 4 * u - bodySize;
            centered(cs, regular, bodySize, TEXT_MUTED, "Find more free books & documents at", cx, moreY);

            float urlY = moreY - 3.5f * u - urlSize;
            float urlW = width(bold, host, urlSize);
            centered(cs, bold, urlSize, BRAND_BLUE, host, cx, urlY);
            cs.setStrokingColor(BRAND_BLUE);
            cs.setLineWidth(0.18f * u);
            cs.moveTo(cx - urlW / 2f, urlY - 0.6f * u);
            cs.lineTo(cx + urlW / 2f, urlY - 0.6f * u);
            cs.stroke();
            addLink(page, new PDRectangle(cx - urlW / 2f - u, urlY - 1.5f * u, urlW + 2 * u, urlSize + 2.5f * u));
            addLink(page, new PDRectangle(cx - logo / 2f, logoY, logo, logo));

            centered(cs, regular, 1.8f * u, TEXT_MUTED,
                    "This file was downloaded with " + name + " - " + tagline + ".", cx, 6 * u);
        }
    }

    /**
     * Vector version of the site logo: blue rounded square with a white "file-down" icon
     * (same shape as the Lucide icon used in the site header).
     */
    private void drawLogo(PDPageContentStream cs, float x, float y, float size) throws IOException {
        cs.saveGraphicsState();
        cs.setNonStrokingColor(LOGO_BLUE);
        roundedRect(cs, x, y, size, size, size * 0.24f);
        cs.fill();

        // Icon drawn in Lucide's 24x24 space (y down), centred at 58% of the square.
        float k = size * 0.58f / 24f;
        float ox = x + (size - 24 * k) / 2f;
        float oy = y + (size - 24 * k) / 2f;
        IconPen p = new IconPen(cs, ox, oy, k);

        cs.setStrokingColor(Color.WHITE);
        cs.setLineWidth(2f * k);
        cs.setLineCapStyle(1);
        cs.setLineJoinStyle(1);
        // page outline with folded corner
        p.move(15, 2); p.line(6, 2); p.curve(4.9f, 2, 4, 2.9f, 4, 4); p.line(4, 20);
        p.curve(4, 21.1f, 4.9f, 22, 6, 22); p.line(18, 22); p.curve(19.1f, 22, 20, 21.1f, 20, 20);
        p.line(20, 7); cs.closePath();
        cs.stroke();
        p.move(14, 2); p.line(14, 6); p.curve(14, 7.1f, 14.9f, 8, 16, 8); p.line(20, 8);
        cs.stroke();
        // download arrow
        p.move(12, 18); p.line(12, 12);
        p.move(9, 15); p.line(12, 18); p.line(15, 15);
        cs.stroke();
        cs.restoreGraphicsState();
    }

    /** Maps Lucide icon coordinates (24x24, y pointing down) onto the page. */
    private record IconPen(PDPageContentStream cs, float ox, float oy, float k) {
        float px(float u) { return ox + u * k; }
        float py(float v) { return oy + (24 - v) * k; }
        void move(float u, float v) throws IOException { cs.moveTo(px(u), py(v)); }
        void line(float u, float v) throws IOException { cs.lineTo(px(u), py(v)); }
        void curve(float u1, float v1, float u2, float v2, float u3, float v3) throws IOException {
            cs.curveTo(px(u1), py(v1), px(u2), py(v2), px(u3), py(v3));
        }
    }

    private void roundedRect(PDPageContentStream cs, float x, float y, float w, float h, float r) throws IOException {
        r = Math.min(r, Math.min(w, h) / 2f);
        float c = r * 0.5523f; // bezier circle constant
        cs.moveTo(x + r, y);
        cs.lineTo(x + w - r, y);
        cs.curveTo(x + w - r + c, y, x + w, y + r - c, x + w, y + r);
        cs.lineTo(x + w, y + h - r);
        cs.curveTo(x + w, y + h - r + c, x + w - r + c, y + h, x + w - r, y + h);
        cs.lineTo(x + r, y + h);
        cs.curveTo(x + r - c, y + h, x, y + h - r + c, x, y + h - r);
        cs.lineTo(x, y + r);
        cs.curveTo(x, y + r - c, x + r - c, y, x + r, y);
        cs.closePath();
    }

    private void centered(PDPageContentStream cs, PDFont font, float size, Color color, String text,
                          float cx, float y) throws IOException {
        cs.beginText();
        cs.setFont(font, size);
        cs.setNonStrokingColor(color);
        cs.newLineAtOffset(cx - width(font, text, size) / 2f, y);
        cs.showText(text);
        cs.endText();
    }

    private void addLink(PDPage page, PDRectangle rect) throws IOException {
        PDAnnotationLink link = new PDAnnotationLink();
        link.setRectangle(rect);
        PDBorderStyleDictionary border = new PDBorderStyleDictionary();
        border.setWidth(0);
        link.setBorderStyle(border);
        PDActionURI action = new PDActionURI();
        action.setURI(url);
        link.setAction(action);
        page.getAnnotations().add(link);
    }

    private static float width(PDFont font, String text, float size) throws IOException {
        return font.getStringWidth(text) / 1000f * size;
    }

    // ---------------------------------------------------------------- TXT / DOC

    private String headerLine() {
        return "Downloaded from " + name + " - " + tagline + " | " + url;
    }

    private void brandTxt(File file) throws IOException {
        String content = Files.readString(file.toPath(), StandardCharsets.UTF_8);
        String body = content.startsWith("﻿") ? content.substring(1) : content;
        String header = "==== " + headerLine() + " ====";
        if (body.startsWith(header)) {
            return;
        }
        String branded = "﻿" + header + "\n\n" + body.stripTrailing() + "\n\n"
                + "------------------------------------------------------------\n"
                + "Thank you for downloading with " + name + " - " + tagline + "!\n"
                + "Find more free books & documents at " + url + "\n";
        Files.writeString(file.toPath(), branded, StandardCharsets.UTF_8);
    }

    private void brandDoc(File file) throws IOException {
        if (DocxWriter.isZip(file)) {
            // Real Word file: add a branded line at the top and a thank-you note at the end.
            DocxWriter.injectParagraphs(file, "branded_" + name.replaceAll("[^A-Za-z0-9]", ""),
                    List.of(new DocxWriter.Para("Downloaded from " + name + " - " + tagline + "  |  " + url,
                            false, 18, "2563EB", false)),
                    List.of(new DocxWriter.Para("Thank you for downloading with " + name + " - " + tagline + "!",
                                    true, 22, "0F172A", true),
                            new DocxWriter.Para("Find more free books & documents at " + url,
                                    false, 20, "2563EB", true)));
            return;
        }
        String content = Files.readString(file.toPath(), StandardCharsets.UTF_8);
        String marker = "<!-- branded-by:" + name + " -->";
        if (content.contains(marker)) {
            return;
        }
        String banner = marker + "<p style=\"font-family:Arial,sans-serif;font-size:10pt;color:#64748b;"
                + "border-bottom:1px solid #e2e8f0;padding-bottom:6px\">Downloaded from <b style=\"color:#2563eb\">"
                + name + "</b> - " + tagline + " &middot; <a href=\"" + url + "\">" + host + "</a></p>";
        String footer = "<hr><p style=\"font-family:Arial,sans-serif;font-size:10pt;color:#64748b;text-align:center\">"
                + "Thank you for downloading with <b style=\"color:#2563eb\">" + name + "</b> - " + tagline
                + "!<br>Find more free books &amp; documents at <a href=\"" + url + "\">" + host + "</a></p>";

        String branded = content;
        int bodyOpen = indexOfIgnoreCase(branded, "<body");
        int bodyTagEnd = bodyOpen >= 0 ? branded.indexOf('>', bodyOpen) : -1;
        if (bodyTagEnd >= 0) {
            branded = branded.substring(0, bodyTagEnd + 1) + banner + branded.substring(bodyTagEnd + 1);
        } else {
            branded = banner + branded;
        }
        int bodyClose = indexOfIgnoreCase(branded, "</body>");
        branded = bodyClose >= 0
                ? branded.substring(0, bodyClose) + footer + branded.substring(bodyClose)
                : branded + footer;
        Files.writeString(file.toPath(), branded, StandardCharsets.UTF_8);
    }

    private static int indexOfIgnoreCase(String s, String needle) {
        return s.toLowerCase(Locale.ROOT).indexOf(needle.toLowerCase(Locale.ROOT));
    }
}
