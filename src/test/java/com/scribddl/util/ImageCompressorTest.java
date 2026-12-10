package com.scribddl.util;

import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class ImageCompressorTest {

    @Test
    void flatLineArtIsKeptLossless() {
        BufferedImage bw = new BufferedImage(400, 400, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 400; y++) for (int x = 0; x < 400; x++) bw.setRGB(x, y, (x / 10 + y / 10) % 2 == 0 ? 0xFFFFFF : 0x000000);
        assertFalse(ImageCompressor.photoLike(bw));
    }

    @Test
    void shadedScansAndPhotosAreCompressed() {
        BufferedImage photo = new BufferedImage(400, 400, BufferedImage.TYPE_INT_RGB);
        Random r = new Random(1);
        for (int y = 0; y < 400; y++) for (int x = 0; x < 400; x++) {
            int v = (x + y) * 255 / 800 + r.nextInt(8);
            photo.setRGB(x, y, v << 16 | v << 8 | v);
        }
        assertTrue(ImageCompressor.photoLike(photo));
        assertTrue(ImageCompressor.isGrey(photo));
        BufferedImage g = ImageCompressor.toGrey(photo);
        assertEquals(BufferedImage.TYPE_BYTE_GRAY, g.getType());
        assertEquals(photo.getRGB(123, 45) & 0xFF, g.getRaster().getSample(123, 45, 0));
    }

    @Test
    void colourPicturesAreNotTurnedGrey() {
        BufferedImage c = new BufferedImage(50, 50, BufferedImage.TYPE_INT_RGB);
        c.setRGB(10, 10, 0x80A040);
        assertFalse(ImageCompressor.isGrey(c));
    }
}
