package com.scribddl.service;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class BrandingServiceTest {

    private final BrandingService branding =
            new BrandingService(true, "ScribeDownloader", "Free Online Tool", "https://dcribddl.vercel.app");

    @Test
    void pdfGetsBadgeAndEndPageOnce(@TempDir Path dir) throws Exception {
        File pdf = dir.resolve("a.pdf").toFile();
        try (PDDocument doc = new PDDocument()) {
            doc.addPage(new PDPage(PDRectangle.A4));
            doc.save(pdf);
        }
        branding.apply(pdf, "pdf", "Sample");
        branding.apply(pdf, "pdf", "Sample");
        String keep = System.getProperty("brand.sample");
        if (keep != null) Files.copy(pdf.toPath(), Path.of(keep));
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            assertEquals(2, doc.getNumberOfPages());
            String text = new PDFTextStripper().getText(doc);
            assertTrue(text.contains("Downloaded from ScribeDownloader"), text);
            assertEquals("ScribeDownloader - Free Online Tool", doc.getDocumentInformation().getCreator());
        }
    }

    @Test
    void textFileAndFileNameCarryTheName(@TempDir Path dir) throws Exception {
        Path txt = dir.resolve("a.txt");
        Files.writeString(txt, "hello");
        branding.apply(txt.toFile(), "txt", "Sample");
        assertTrue(Files.readString(txt).contains("Downloaded from ScribeDownloader"));
        assertEquals("Book - ScribeDownloader.pdf", branding.brandedFileName("Book", "pdf"));
    }
}
