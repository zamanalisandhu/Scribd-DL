package com.scribddl.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PageTextCheckTest {

    @Test
    void detectsHindiTextRuns() {
        String page = "<div class=\"text_layer\"><span class=\"a\" style=\"left:10px\">जीवन के बारह नियम</span>"
                + "<span class=\"a\">अव्यवस्था से व्यवस्था की ओर</span></div>";
        assertTrue(ScribdService.hasRealText(page));
    }

    @Test
    void imageOnlyPageHasNoText() {
        String page = "<div class=\"image_layer\"><img src=\"https://html.scribdassets.com/x/images/3-abc.jpg\"></div>"
                + "<span class=\"a\">&nbsp; </span>";
        assertFalse(ScribdService.hasRealText(page));
    }
}
