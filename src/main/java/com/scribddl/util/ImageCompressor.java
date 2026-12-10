package com.scribddl.util;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdfwriter.compress.CompressParameters;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Makes PDFs with big page pictures smaller without visible change.
 *
 * Chrome stores every picture losslessly, so books made of scanned or designed pages come out at
 * ~0.4 MB per page. Large pictures with smooth shades (photos, designed pages, scans, which Scribd
 * itself serves as JPEG) are saved again as high-quality JPEG at the same pixel size; grey pictures
 * stored as colour are saved as grey. Left as they are: text (it is real text, not a picture),
 * small pictures, pictures with transparency, flat few-colour pictures such as line art or pure
 * black-and-white (JPEG blurs their sharp edges), pictures already in JPEG, and any picture that
 * would not shrink by at least 30%.
 */
public final class ImageCompressor {

    private static final Logger log = LoggerFactory.getLogger(ImageCompressor.class);

    static final float JPEG_QUALITY = 0.90f;
    static final int MIN_PIXELS = 150_000;        // ~390 x 390
    static final int MIN_BYTES = 80_000;
    static final double MUST_SHRINK_TO = 0.70;     // keep the JPEG only if it is at most 70% of the original
    static final int MIN_DISTINCT_COLOURS = 64;    // fewer (in a sample) = flat line art, left lossless
    static final int GREY_TOLERANCE = 2;           // colour pictures whose channels differ by at most this are grey

    private ImageCompressor() {}

    /** Outcome of the last compression run in a child process, for /api/health. */
    public static volatile String lastResult = "none";

    /** Result of one file: bytes before and after, and how many pictures were replaced. */
    public record Result(long before, long after, int replaced) {}

    /**
     * Compresses the pictures of {@code pdf} in place. On any problem the file is left untouched.
     */
    public static Result compress(File pdf) {
        long before = pdf.length();
        File tmp = new File(pdf.getParentFile(), pdf.getName() + ".cmp.tmp");
        int[] replaced = {0};
        try (PDDocument doc = Loader.loadPDF(pdf, IOUtils.createTempFileOnlyStreamCache())) {
            Map<COSStream, PDImageXObject> done = new IdentityHashMap<>();
            Set<COSBase> visitedForms = new HashSet<>();
            for (PDPage page : doc.getPages()) {
                process(doc, page.getResources(), done, visitedForms, replaced);
            }
            if (replaced[0] == 0) return new Result(before, before, 0);
            doc.save(tmp, CompressParameters.NO_COMPRESSION);
        } catch (Throwable t) {
            log.warn("Picture compression skipped for {}: {}", pdf.getName(), t.toString());
            tmp.delete();
            return new Result(before, before, 0);
        }
        try {
            if (tmp.length() > 1000 && tmp.length() < before) {
                Files.move(tmp.toPath(), pdf.toPath(), StandardCopyOption.REPLACE_EXISTING);
                return new Result(before, pdf.length(), replaced[0]);
            }
        } catch (IOException e) {
            log.warn("Could not replace {} with its compressed copy: {}", pdf.getName(), e.getMessage());
        }
        tmp.delete();
        return new Result(before, before, 0);
    }

    private static void process(PDDocument doc, PDResources res, Map<COSStream, PDImageXObject> done,
                                Set<COSBase> visitedForms, int[] replaced) throws IOException {
        if (res == null) return;
        for (COSName name : res.getXObjectNames()) {
            PDXObject x;
            try {
                x = res.getXObject(name);
            } catch (IOException e) {
                continue;
            }
            if (x instanceof PDFormXObject form) {
                if (visitedForms.add(form.getCOSObject())) {
                    process(doc, form.getResources(), done, visitedForms, replaced);
                }
            } else if (x instanceof PDImageXObject img) {
                COSStream key = img.getCOSObject();
                PDImageXObject smaller = done.computeIfAbsent(key, k -> smallerVersion(doc, img));
                if (smaller != null && smaller != img) {
                    res.put(name, smaller);
                    replaced[0]++;
                }
            }
        }
    }

    /** The JPEG replacement for a picture, or the picture itself when it should stay as it is. */
    private static PDImageXObject smallerVersion(PDDocument doc, PDImageXObject img) {
        try {
            if (!worthTrying(img)) return img;
            long oldBytes = img.getCOSObject().getLength();
            BufferedImage bi = img.getImage();
            if (bi == null || bi.getColorModel().hasAlpha() || !photoLike(bi)) return img;
            if (bi.getType() != BufferedImage.TYPE_BYTE_GRAY && isGrey(bi)) bi = toGrey(bi);
            PDImageXObject jpg = JPEGFactory.createFromImage(doc, bi, JPEG_QUALITY);
            if (jpg.getCOSObject().getLength() > oldBytes * MUST_SHRINK_TO) return img;
            return jpg;
        } catch (Throwable t) {
            return img;
        }
    }

    static boolean worthTrying(PDImageXObject img) throws IOException {
        if (img.isStencil() || img.getBitsPerComponent() != 8) return false;
        if (img.getCOSObject().getItem(COSName.SMASK) != null || img.getCOSObject().getItem(COSName.MASK) != null) return false;
        if ((long) img.getWidth() * img.getHeight() < MIN_PIXELS) return false;
        if (img.getCOSObject().getLength() < MIN_BYTES) return false;
        List<COSName> filters = img.getStream().getFilters();
        for (COSName f : filters) {
            if (COSName.DCT_DECODE.equals(f) || COSName.JPX_DECODE.equals(f) || COSName.JBIG2_DECODE.equals(f)
                    || COSName.CCITTFAX_DECODE.equals(f)) return false;
        }
        int comps = img.getColorSpace().getNumberOfComponents();
        return comps == 1 || comps == 3;
    }

    private static int sampleStep(BufferedImage bi) {
        return Math.max(1, (int) Math.sqrt((double) bi.getWidth() * bi.getHeight() / 40_000));
    }

    /**
     * Photos, scans and designed pages have smooth shades (many distinct colours); flat line art
     * and pure black-and-white have few. Counts exact colours over a grid of ~40k sample points.
     */
    static boolean photoLike(BufferedImage bi) {
        int step = sampleStep(bi);
        Set<Integer> colours = new HashSet<>();
        for (int y = 0; y < bi.getHeight(); y += step) {
            for (int x = 0; x < bi.getWidth(); x += step) {
                colours.add(bi.getRGB(x, y) & 0xFFFFFF);
                if (colours.size() >= MIN_DISTINCT_COLOURS) return true;
            }
        }
        return false;
    }

    /** Whether every pixel has (nearly) equal red, green and blue: checked on all pixels. */
    static boolean isGrey(BufferedImage bi) {
        for (int y = 0; y < bi.getHeight(); y++) {
            for (int x = 0; x < bi.getWidth(); x++) {
                int rgb = bi.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF, g = (rgb >> 8) & 0xFF, b = rgb & 0xFF;
                if (Math.abs(r - g) > GREY_TOLERANCE || Math.abs(g - b) > GREY_TOLERANCE || Math.abs(r - b) > GREY_TOLERANCE) return false;
            }
        }
        return true;
    }

    static BufferedImage toGrey(BufferedImage bi) {
        BufferedImage g = new BufferedImage(bi.getWidth(), bi.getHeight(), BufferedImage.TYPE_BYTE_GRAY);
        var raster = g.getRaster();
        for (int y = 0; y < bi.getHeight(); y++) {
            for (int x = 0; x < bi.getWidth(); x++) {
                int rgb = bi.getRGB(x, y);
                raster.setSample(x, y, 0, (((rgb >> 16) & 0xFF) + ((rgb >> 8) & 0xFF) + (rgb & 0xFF) + 1) / 3);
            }
        }
        return g;
    }

    /**
     * Command line: {@code ImageCompressor file.pdf} compresses the file in place;
     * {@code ImageCompressor in.pdf out.pdf} writes a compressed copy. Prints one "RESULT" line.
     */
    public static void main(String[] args) throws IOException {
        File out = new File(args[args.length - 1]);
        if (args.length > 1) Files.copy(new File(args[0]).toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING);
        long t = System.nanoTime();
        Result r = compress(out);
        System.out.printf("RESULT %s: %.1f MB -> %.1f MB, %d pictures, %d ms%n", out.getName(), r.before() / 1e6,
                r.after() / 1e6, r.replaced(), (System.nanoTime() - t) / 1_000_000);
    }

    /**
     * Compresses {@code pdf} in a separate short-lived Java process. The picture code (colour
     * conversion, JPEG encoder) keeps native memory the server would not give back, which on a
     * 512 MB host left too little room for Chrome; a separate process returns all of it when it exits.
     * Call it when Chrome is not running for this document. On any problem the file stays as it was.
     */
    public static String compressInChildProcess(File pdf, int heapMb, int timeoutSec) {
        String r = runChild(pdf, heapMb, timeoutSec);
        lastResult = r;
        return r;
    }

    private static String runChild(File pdf, int heapMb, int timeoutSec) {
        try {
            String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            String cp = System.getProperty("java.class.path", "");
            List<String> cmd = new ArrayList<>(List.of(javaBin, "-Xmx" + heapMb + "m", "-Xss512k", "-XX:+UseSerialGC",
                    "-XX:TieredStopAtLevel=1", "-XX:+ExitOnOutOfMemoryError", "-Djava.awt.headless=true"));
            if (cp.endsWith(".jar") && !cp.contains(File.pathSeparator)) {
                // Spring Boot jar: its classes are nested, so start through the Boot launcher.
                cmd.addAll(List.of("-cp", cp, "-Dloader.main=" + ImageCompressor.class.getName(),
                        "org.springframework.boot.loader.launch.PropertiesLauncher"));
            } else {
                cmd.addAll(List.of("-cp", cp, ImageCompressor.class.getName()));
            }
            cmd.add(pdf.getAbsolutePath());
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String[] result = {"no result"};
            Thread reader = new Thread(() -> {
                try (var in = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = in.readLine()) != null) if (line.startsWith("RESULT")) result[0] = line;
                } catch (IOException ignored) {
                }
            }, "compress-output");
            reader.setDaemon(true);
            reader.start();
            if (!p.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                new File(pdf.getParentFile(), pdf.getName() + ".cmp.tmp").delete();
                return "timed out after " + timeoutSec + " s";
            }
            reader.join(2000);
            return p.exitValue() == 0 ? result[0] : "exit " + p.exitValue() + ", " + result[0];
        } catch (Exception e) {
            return "not run: " + e.getMessage();
        }
    }
}
