package com.scribddl.util;

import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class MojibakeFixerTest {

    private static final Charset CP1252 = Charset.forName("windows-1252");

    private static final String HINDI = "द कम्पाउंड इफ़ेक्ट — आपकी आय, जीवन और सफलता को नई ऊँचाईयों पर ले जाएँ";

    /** Simulates a browser that decoded UTF-8 bytes as ISO-8859-1 (every byte becomes one char). */
    private static String garbleLatin1(String s) {
        return new String(s.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
    }

    /**
     * Simulates a browser decoding UTF-8 bytes as Windows-1252. Like browsers (and unlike Java's decoder,
     * which emits U+FFFD), bytes undefined in CP1252 (0x81, 0x8D, 0x8F, 0x90, 0x9D) map to C1 controls.
     */
    private static String garbleCp1252(String s) {
        StringBuilder sb = new StringBuilder();
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            int u = b & 0xFF;
            if (u == 0x81 || u == 0x8D || u == 0x8F || u == 0x90 || u == 0x9D) {
                sb.append((char) u);
            } else {
                sb.append(new String(new byte[]{b}, CP1252));
            }
        }
        return sb.toString();
    }

    @Test
    void repairsHindiDecodedAsLatin1() {
        String garbled = garbleLatin1(HINDI);
        assertNotEquals(HINDI, garbled);
        assertEquals(HINDI, MojibakeFixer.fix(garbled));
    }

    @Test
    void repairsCurlyQuotesDecodedAsCp1252() {
        String original = "It’s a “test” – done…";
        String garbled = garbleCp1252(original);
        assertTrue(garbled.contains("â€"));
        assertEquals(original, MojibakeFixer.fix(garbled));
    }

    @Test
    void repairsDoubleEncodedText() {
        String twice = garbleLatin1(garbleLatin1(HINDI));
        assertEquals(HINDI, MojibakeFixer.fix(twice));
    }

    @Test
    void repairsOnlyTheGarbledPartOfMixedText() {
        String mixed = "Title: " + garbleLatin1("सफलता") + " (2021) — ok";
        assertEquals("Title: सफलता (2021) — ok", MojibakeFixer.fix(mixed));
    }

    @Test
    void leavesCorrectTextUntouched() {
        assertSame(HINDI, MojibakeFixer.fix(HINDI));
        String latin = "café naïve résumé Ångström ©2024 £5 ½";
        assertSame(latin, MojibakeFixer.fix(latin));
        String english = "The Compound Effect - Darren Hardy";
        assertSame(english, MojibakeFixer.fix(english));
        assertNull(MojibakeFixer.fix(null));
        assertEquals("", MojibakeFixer.fix(""));
    }

    @Test
    void detectsGarbledRenderedText() {
        String garbledPage = garbleLatin1(HINDI + "\n" + HINDI + "\n" + HINDI);
        assertTrue(MojibakeFixer.looksLikeMojibake(garbledPage));
    }

    @Test
    void doesNotFlagCorrectRenderedText() {
        // Real PDF text from Scribd fonts: Devanagari mixed with private-use glyphs and NBSPs.
        String realPdfText = " \nअंधेरे कमरे म बैठा इंसान…\n बाहर से बक   ु ल च";
        assertFalse(MojibakeFixer.looksLikeMojibake(realPdfText));
        assertFalse(MojibakeFixer.looksLikeMojibake("café naïve résumé, Ångström ©2024"));
        assertFalse(MojibakeFixer.looksLikeMojibake(""));
        assertFalse(MojibakeFixer.looksLikeMojibake(null));
    }

    @Test
    void asciiSafeHtmlEscapesTextButNotStyles() {
        String html = "<html><head><style>.x{font-family:'é'}</style></head><body><p title=\"द\">द ok</p></body></html>";
        String safe = MojibakeFixer.toAsciiSafeHtml(html);
        assertTrue(safe.contains("<style>.x{font-family:'é'}</style>"));
        assertTrue(safe.contains("<p title=\"&#2342;\">&#2342; ok</p>"));
        String outsideStyle = safe.replace("<style>.x{font-family:'é'}</style>", "");
        assertTrue(outsideStyle.chars().allMatch(c -> c < 0x80));
    }
}
