package com.scribddl.util;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Detects and repairs "mojibake": UTF-8 text that was wrongly decoded as Windows-1252 / ISO-8859-1
 * (e.g. Hindi "द" showing up as "à¤¦", or "’" as "â€™").
 *
 * <p>The repair works on runs of characters that could have come from a single-byte decode. Each run is
 * turned back into bytes and strictly re-decoded as UTF-8; it is replaced only if that succeeds. Correct
 * text is therefore left alone: real Devanagari/CJK characters are never part of a run, and legitimate
 * Latin-1 text such as "café" is not valid UTF-8 when re-encoded, so it is kept as is.
 */
public final class MojibakeFixer {

    /** Windows-1252 characters in the 0x80–0x9F range that differ from ISO-8859-1. */
    private static final Map<Character, Byte> CP1252_SPECIALS = new HashMap<>();

    static {
        char[] chars = {'€', '‚', 'ƒ', '„', '…', '†', '‡', 'ˆ', '‰',
                'Š', '‹', 'Œ', 'Ž', '‘', '’', '“', '”', '•',
                '–', '—', '˜', '™', 'š', '›', 'œ', 'ž', 'Ÿ'};
        int[] bytes = {0x80, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89, 0x8A, 0x8B, 0x8C, 0x8E, 0x91, 0x92,
                0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9A, 0x9B, 0x9C, 0x9E, 0x9F};
        for (int i = 0; i < chars.length; i++) {
            CP1252_SPECIALS.put(chars[i], (byte) bytes[i]);
        }
    }

    /** A run that starts with a UTF-8 lead byte (as Latin-1/CP1252) and continues with byte-range characters. */
    private static final Pattern CANDIDATE_RUN = Pattern.compile(
            "[\\u00C2-\\u00F4][\\u0080-\\u00FF\\u20AC\\u201A\\u0192\\u201E\\u2026\\u2020\\u2021\\u02C6\\u2030"
                    + "\\u0160\\u2039\\u0152\\u017D\\u2018\\u2019\\u201C\\u201D\\u2022\\u2013\\u2014\\u02DC\\u2122"
                    + "\\u0161\\u203A\\u0153\\u017E\\u0178]+");

    private static final int MAX_PASSES = 3; // handles text that was double/triple encoded

    private MojibakeFixer() {
    }

    /** Returns the text with all repairable mojibake runs fixed, or the same instance if nothing changed. */
    public static String fix(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String current = text;
        for (int pass = 0; pass < MAX_PASSES; pass++) {
            String next = fixOnePass(current);
            if (next.equals(current)) {
                break;
            }
            current = next;
        }
        return current.equals(text) ? text : current;
    }

    /** True when the text contains enough repairable mojibake to be considered garbled. */
    public static boolean looksLikeMojibake(String text) {
        return mojibakeRatio(text) >= 0.02 && countRepairableRuns(text) >= 3;
    }

    /** Share of non-whitespace characters that belong to repairable mojibake runs (0.0 – 1.0). */
    public static double mojibakeRatio(String text) {
        if (text == null || text.isEmpty()) {
            return 0.0;
        }
        long nonSpace = text.codePoints().filter(cp -> !Character.isWhitespace(cp) && cp != 0xA0).count();
        if (nonSpace == 0) {
            return 0.0;
        }
        int badChars = 0;
        Matcher m = CANDIDATE_RUN.matcher(text);
        while (m.find()) {
            if (tryRepair(m.group()) != null) {
                badChars += m.group().length();
            }
        }
        return badChars / (double) nonSpace;
    }

    private static int countRepairableRuns(String text) {
        if (text == null) {
            return 0;
        }
        int runs = 0;
        Matcher m = CANDIDATE_RUN.matcher(text);
        while (m.find()) {
            if (tryRepair(m.group()) != null) {
                runs++;
            }
        }
        return runs;
    }

    private static String fixOnePass(String text) {
        Matcher m = CANDIDATE_RUN.matcher(text);
        StringBuilder out = null;
        int last = 0;
        while (m.find()) {
            String repaired = tryRepair(m.group());
            if (repaired == null) {
                continue;
            }
            if (out == null) {
                out = new StringBuilder(text.length());
            }
            out.append(text, last, m.start()).append(repaired);
            last = m.end();
        }
        if (out == null) {
            return text;
        }
        out.append(text, last, text.length());
        return out.toString();
    }

    /** Re-encodes the run as single-byte and strictly decodes it as UTF-8; null if it is not mojibake. */
    private static String tryRepair(String run) {
        byte[] bytes = new byte[run.length()];
        for (int i = 0; i < run.length(); i++) {
            char c = run.charAt(i);
            if (c <= 0xFF) {
                bytes[i] = (byte) c;
            } else {
                Byte b = CP1252_SPECIALS.get(c);
                if (b == null) {
                    return null;
                }
                bytes[i] = b;
            }
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            CharBuffer decoded = decoder.decode(ByteBuffer.wrap(bytes));
            String result = decoded.toString();
            // A genuine repair always shortens the run (multi-byte sequences collapse to one char).
            return result.length() < run.length() ? result : null;
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /**
     * Rewrites every non-ASCII character outside &lt;style&gt; blocks as a numeric character reference
     * (e.g. "द" becomes "&amp;#2342;"). The result is pure ASCII, so it renders correctly no matter which
     * encoding the browser assumes.
     */
    public static String toAsciiSafeHtml(String html) {
        if (html == null) {
            return null;
        }
        StringBuilder out = new StringBuilder(html.length() + 1024);
        String lower = html.toLowerCase();
        int i = 0;
        while (i < html.length()) {
            int styleStart = lower.indexOf("<style", i);
            int end = (styleStart == -1) ? html.length() : styleStart;
            escapeNonAscii(html, i, end, out);
            if (styleStart == -1) {
                break;
            }
            int styleEnd = lower.indexOf("</style>", styleStart);
            int copyEnd = (styleEnd == -1) ? html.length() : styleEnd + "</style>".length();
            out.append(html, styleStart, copyEnd);
            i = copyEnd;
        }
        return out.toString();
    }

    private static void escapeNonAscii(String s, int from, int to, StringBuilder out) {
        for (int i = from; i < to; ) {
            int cp = s.codePointAt(i);
            if (cp == 0xFEFF) {
                // drop stray BOMs inside the document
            } else if (cp < 0x80) {
                out.append((char) cp);
            } else {
                out.append("&#").append(cp).append(';');
            }
            i += Character.charCount(cp);
        }
    }
}
