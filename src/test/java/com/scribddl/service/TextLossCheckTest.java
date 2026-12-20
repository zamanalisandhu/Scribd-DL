package com.scribddl.service;

import com.scribddl.model.DocInfo;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TextLossCheckTest {

    @Test
    void brandingBadgeIsNotCountedAsPageText() {
        assertFalse(ScribdService.hasOwnText("Downloaded from ScribeDownloader\n", "ScribeDownloader"));
        assertFalse(ScribdService.hasOwnText("ScribeDownloader FREE DOWNLOADER", "ScribeDownloader"));
        assertTrue(ScribdService.hasOwnText("PROPOSAL USAHA MAKANAN\nTAHUN PELAJARAN 2023\nDownloaded from ScribeDownloader", "ScribeDownloader"));
    }

    @Test
    void countsSourcePagesThatHaveText() {
        DocInfo info = new DocInfo();
        info.setPerPageText(List.of(
                List.of("KATA PENGANTAR", "Segala puja dan puji syukur"),
                List.of(),
                List.of("short")));
        assertEquals(1, ScribdService.sourceTextPageCount(info));
    }

    @Test
    void directDownloadMustBeTheRealFile() {
        byte[] html = "<!doctype html><html>login</html>".getBytes(StandardCharsets.UTF_8);
        assertFalse(ScribdService.looksLikeFormat(html, "pdf"));
        assertFalse(ScribdService.looksLikeFormat(html, "docx"));
        assertFalse(ScribdService.looksLikeFormat(html, "txt"));
        assertTrue(ScribdService.looksLikeFormat("%PDF-1.7".getBytes(StandardCharsets.UTF_8), "pdf"));
        assertTrue(ScribdService.looksLikeFormat("PK\u0003\u0004".getBytes(StandardCharsets.UTF_8), "docx"));
    }
}
