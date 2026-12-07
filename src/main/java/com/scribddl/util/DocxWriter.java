package com.scribddl.util;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Writes a minimal, standards-compliant Word (.docx / Office Open XML) file without extra dependencies,
 * and can inject branding paragraphs into an existing .docx.
 */
public final class DocxWriter {

    private static final String W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";

    private DocxWriter() {
    }

    /** A paragraph of plain text with simple styling. */
    public record Para(String text, boolean bold, int halfPoints, String color, boolean centered) {
        public static Para body(String text) {
            return new Para(text, false, 22, null, false);
        }
    }

    /**
     * Writes a .docx with a title, metadata lines and one section per page (page breaks between pages).
     */
    public static void write(File out, String title, String author, List<String> metaLines,
                             List<List<String>> pages) throws IOException {
        StringBuilder body = new StringBuilder();
        body.append(paragraph(new Para(title, true, 36, "1E40AF", false)));
        for (String meta : metaLines) {
            body.append(paragraph(new Para(meta, false, 20, "64748B", false)));
        }
        for (int i = 0; i < pages.size(); i++) {
            if (i > 0) {
                body.append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>");
            }
            body.append(paragraph(new Para("Page " + (i + 1), true, 20, "94A3B8", false)));
            for (String line : pages.get(i)) {
                body.append(paragraph(Para.body(line)));
            }
        }

        Map<String, String> parts = new LinkedHashMap<>();
        parts.put("[Content_Types].xml", CONTENT_TYPES);
        parts.put("_rels/.rels", ROOT_RELS);
        parts.put("word/_rels/document.xml.rels", DOC_RELS);
        parts.put("word/styles.xml", STYLES);
        parts.put("docProps/core.xml", coreProps(title, author));
        parts.put("word/document.xml", document(body.toString()));

        try (OutputStream os = Files.newOutputStream(out.toPath()); ZipOutputStream zip = new ZipOutputStream(os)) {
            for (Map.Entry<String, String> e : parts.entrySet()) {
                zip.putNextEntry(new ZipEntry(e.getKey()));
                zip.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
    }

    /** True when the file is a zip (every .docx is). */
    public static boolean isZip(File f) {
        try (InputStream in = Files.newInputStream(f.toPath())) {
            return in.read() == 'P' && in.read() == 'K';
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Adds paragraphs at the top and bottom of word/document.xml. Returns false (and leaves the file untouched)
     * when the marker bookmark is already present or the document cannot be modified.
     */
    public static boolean injectParagraphs(File docx, String marker, List<Para> top, List<Para> bottom) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream zin = new ZipInputStream(Files.newInputStream(docx.toPath()))) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                zin.transferTo(buf);
                entries.put(e.getName(), buf.toByteArray());
            }
        }
        byte[] docBytes = entries.get("word/document.xml");
        if (docBytes == null) {
            return false;
        }
        String xml = new String(docBytes, StandardCharsets.UTF_8);
        String bookmark = "w:name=\"" + marker + "\"";
        if (xml.contains(bookmark)) {
            return false;
        }
        int bodyOpen = xml.indexOf("<w:body>");
        int sectPr = xml.lastIndexOf("<w:sectPr");
        int bodyClose = xml.lastIndexOf("</w:body>");
        if (bodyOpen < 0 || bodyClose < 0) {
            return false;
        }
        int bottomAt = (sectPr > bodyOpen) ? sectPr : bodyClose;

        StringBuilder topXml = new StringBuilder("<w:bookmarkStart w:id=\"9901\" " + bookmark + "/><w:bookmarkEnd w:id=\"9901\"/>");
        for (Para p : top) topXml.append(paragraph(p));
        StringBuilder bottomXml = new StringBuilder();
        for (Para p : bottom) bottomXml.append(paragraph(p));

        int topAt = bodyOpen + "<w:body>".length();
        String updated = xml.substring(0, topAt) + topXml + xml.substring(topAt, bottomAt) + bottomXml + xml.substring(bottomAt);
        entries.put("word/document.xml", updated.getBytes(StandardCharsets.UTF_8));

        Path tmp = Files.createTempFile(docx.toPath().toAbsolutePath().getParent(), "brand_", ".docx");
        try {
            try (ZipOutputStream zout = new ZipOutputStream(Files.newOutputStream(tmp))) {
                for (Map.Entry<String, byte[]> en : entries.entrySet()) {
                    zout.putNextEntry(new ZipEntry(en.getKey()));
                    zout.write(en.getValue());
                    zout.closeEntry();
                }
            }
            Files.move(tmp, docx.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
        return true;
    }

    // ------------------------------------------------------------------ XML helpers

    private static String paragraph(Para p) {
        StringBuilder sb = new StringBuilder("<w:p>");
        if (p.centered()) {
            sb.append("<w:pPr><w:jc w:val=\"center\"/></w:pPr>");
        }
        sb.append("<w:r><w:rPr>");
        if (p.bold()) sb.append("<w:b/><w:bCs/>");
        if (p.color() != null) sb.append("<w:color w:val=\"").append(p.color()).append("\"/>");
        sb.append("<w:sz w:val=\"").append(p.halfPoints()).append("\"/><w:szCs w:val=\"").append(p.halfPoints()).append("\"/>");
        sb.append("</w:rPr><w:t xml:space=\"preserve\">").append(escape(p.text())).append("</w:t></w:r></w:p>");
        return sb.toString();
    }

    /** XML-escapes text and drops characters that are not allowed in XML 1.0. */
    static String escape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        s.codePoints().forEach(cp -> {
            switch (cp) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                default -> {
                    boolean allowed = cp == 0x9 || cp == 0xA || cp == 0xD
                            || (cp >= 0x20 && cp <= 0xD7FF) || (cp >= 0xE000 && cp <= 0xFFFD) || cp >= 0x10000;
                    if (allowed) sb.appendCodePoint(cp);
                }
            }
        });
        return sb.toString();
    }

    private static String document(String body) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<w:document xmlns:w=\"" + W_NS + "\"><w:body>" + body
                + "<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/>"
                + "<w:pgMar w:top=\"1134\" w:right=\"1134\" w:bottom=\"1134\" w:left=\"1134\" w:header=\"708\" w:footer=\"708\" w:gutter=\"0\"/>"
                + "</w:sectPr></w:body></w:document>";
    }

    private static String coreProps(String title, String author) {
        String now = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<cp:coreProperties xmlns:cp=\"http://schemas.openxmlformats.org/package/2006/metadata/core-properties\" "
                + "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:dcterms=\"http://purl.org/dc/terms/\" "
                + "xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">"
                + "<dc:title>" + escape(title) + "</dc:title>"
                + "<dc:creator>" + escape(author) + "</dc:creator>"
                + "<dcterms:created xsi:type=\"dcterms:W3CDTF\">" + now + "</dcterms:created>"
                + "</cp:coreProperties>";
    }

    private static final String CONTENT_TYPES = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
            + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
            + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
            + "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>"
            + "<Override PartName=\"/word/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml\"/>"
            + "<Override PartName=\"/docProps/core.xml\" ContentType=\"application/vnd.openxmlformats-package.core-properties+xml\"/>"
            + "</Types>";

    private static final String ROOT_RELS = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
            + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/>"
            + "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties\" Target=\"docProps/core.xml\"/>"
            + "</Relationships>";

    private static final String DOC_RELS = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
            + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>"
            + "</Relationships>";

    // Calibri for Latin text, Nirmala UI for Devanagari/complex scripts (ships with Windows).
    private static final String STYLES = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<w:styles xmlns:w=\"" + W_NS + "\">"
            + "<w:docDefaults><w:rPrDefault><w:rPr>"
            + "<w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\" w:eastAsia=\"Calibri\" w:cs=\"Nirmala UI\"/>"
            + "<w:sz w:val=\"22\"/><w:szCs w:val=\"22\"/><w:lang w:val=\"en-US\" w:bidi=\"hi-IN\"/>"
            + "</w:rPr></w:rPrDefault>"
            + "<w:pPrDefault><w:pPr><w:spacing w:after=\"120\" w:line=\"276\" w:lineRule=\"auto\"/></w:pPr></w:pPrDefault>"
            + "</w:docDefaults>"
            + "<w:style w:type=\"paragraph\" w:default=\"1\" w:styleId=\"Normal\"><w:name w:val=\"Normal\"/></w:style>"
            + "</w:styles>";
}
