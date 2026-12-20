package com.scribddl.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BlockedDocsTest {

    private static final String URL = "https://www.scribd.com/document/%s/Some-Title-2020";

    @Test
    void blockedDocumentsAreRefusedByIdAndByLink() {
        ScribdService service = new ScribdService(null, null, null);
        service.setBlockedDocs("111222333, https://www.scribd.com/doc/444555666/My-Book-2020\n777888999");
        for (String id : new String[]{"111222333", "444555666", "777888999"}) {
            String url = URL.formatted(id);
            ScribdService.BuildState state = service.buildStatus(url, "pdf", true);
            assertEquals("failed", state.state());
            assertEquals(451, state.status());
            assertTrue(state.error().startsWith(ScribdService.DOC_BLOCKED));
            Exception info = assertThrows(IllegalStateException.class, () -> service.extractDocInfo(url, null));
            assertTrue(info.getMessage().startsWith(ScribdService.DOC_BLOCKED));
            assertThrows(IllegalStateException.class, () -> service.downloadDocument(url, "txt", "cookie=1"));
        }
    }
}
