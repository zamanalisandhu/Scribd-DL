package com.scribddl.service;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.PDFTextStripperByArea;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.awt.geom.Rectangle2D;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class BrandingServiceTest {

    private final BrandingService branding =
            new BrandingService(true, "ScribeSaver", "Free Online Tool", "https://scribesaver.com");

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
            assertTrue(text.contains("Downloaded from ScribeSaver.com"), text);
            assertTrue(text.contains("documents at") && text.split("ScribeSaver\\.com", -1).length == 3, "badge and last page: " + text);
            assertEquals(1, doc.getPage(0).getAnnotations().size());
            PDRectangle link = doc.getPage(0).getAnnotations().get(0).getRectangle();
            PDFTextStripperByArea area = new PDFTextStripperByArea();
            area.addRegion("link", new Rectangle2D.Float(link.getLowerLeftX(),
                    PDRectangle.A4.getHeight() - link.getUpperRightY(), link.getWidth(), link.getHeight()));
            area.extractRegions(doc.getPage(0));
            assertEquals("Downloaded from ScribeSaver.com", area.getTextForRegion("link").strip(), "the whole badge is clickable");
            assertEquals(3, doc.getPage(1).getAnnotations().size());
            assertEquals("ScribeSaver - Free Online Tool", doc.getDocumentInformation().getCreator());
        }
    }

    @Test
    void emptyBrandUrlFallsBackToTheSite(@TempDir Path dir) throws Exception {
        assertTrue(brandedText(dir.resolve("empty.txt"), "").contains("https://scribesaver.com"));
        String own = brandedText(dir.resolve("own.txt"), "https://example.com");
        assertTrue(own.contains("https://example.com"));
        assertFalse(own.contains("scribesaver.com"));
    }

    private static String brandedText(Path txt, String brandUrl) throws Exception {
        Files.writeString(txt, "hello");
        new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withPropertyValues("BRAND_URL=" + brandUrl)
                .withUserConfiguration(BrandingService.class)
                .run(ctx -> ctx.getBean(BrandingService.class).apply(txt.toFile(), "txt", "Sample"));
        return Files.readString(txt);
    }

    @Test
    void textFileAndFileNameCarryTheName(@TempDir Path dir) throws Exception {
        Path txt = dir.resolve("a.txt");
        Files.writeString(txt, "hello");
        branding.apply(txt.toFile(), "txt", "Sample");
        assertTrue(Files.readString(txt).contains("Downloaded from ScribeSaver"));
        assertEquals("Book - ScribeSaver.pdf", branding.brandedFileName("Book", "pdf"));
    }
}
