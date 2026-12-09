package com.scribddl.service;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TtfsCssTest {

    @Test
    void readsEveryFontFromScribdTtfsCss() {
        String css = "\n@font-face { src: url(data:font/opentype;base64,AAEAAA+/=) format('truetype'); font-family: ff0; font-weight: normal; font-style: normal; }\n"
                + "span.ff0 { display: inline; }\ndiv.ff0, p.ff0 { display: block; }\n\n"
                + "@font-face { src: url(data:font/opentype;base64,BBBB) format('truetype'); font-family: ff12; font-weight: normal; }\n";
        Map<Integer, String> fonts = ScribdService.parseTtfsCss(css);
        assertEquals(2, fonts.size());
        assertEquals("AAEAAA+/=", fonts.get(0));
        assertEquals("BBBB", fonts.get(12));
    }
}
