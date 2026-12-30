package org.dce.ed.exobiology.scan;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.util.List;
import java.util.Locale;

/** The genus name under "Signals filter" at the top of the surface scanner. */
final class FilterName {

    private FilterName() {
    }

    /** The orange name as black text on white, enlarged for the text reader. */
    static BufferedImage picture(BufferedImage screen) {
        double s = screen.getHeight() / 1440.0;
        int w = (int) (600 * s);
        int h = (int) (48 * s);
        int x0 = screen.getWidth() / 2 - w / 2;
        int y0 = (int) (226 * s);
        BufferedImage name = new BufferedImage(w + 40, h + 40, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = name.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, name.getWidth(), name.getHeight());
        g.dispose();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int c = screen.getRGB(x0 + x, y0 + y);
                int r = (c >> 16) & 255;
                int b = c & 255;
                if (r > 150 && b < 0.45 * r) {
                    int v = 255 - Math.max(0, Math.min(255, (int) ((r - b - 60) * 2.2)));
                    name.setRGB(x + 20, y + 20, v << 16 | v << 8 | v);
                }
            }
        }
        BufferedImage big = new BufferedImage(name.getWidth() * 2, name.getHeight() * 2, BufferedImage.TYPE_INT_RGB);
        g = big.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.drawImage(name, 0, 0, big.getWidth(), big.getHeight(), null);
        g.dispose();
        return big;
    }

    /** The closest genus, allowing for slips such as FRIJTEXA for Frutexa; null when it is none of them. */
    static String match(String read, List<String> genuses) {
        String text = letters(read);
        String best = null;
        int bestOff = Integer.MAX_VALUE;
        for (String genus : genuses) {
            String want = letters(genus);
            int off = distance(text, want);
            if (off <= want.length() / 3 && off < bestOff) {
                best = genus;
                bestOff = off;
            }
        }
        return best;
    }

    private static String letters(String s) {
        return s.replaceAll("[^\\p{L}]", "").toUpperCase(Locale.ROOT);
    }

    /** Letters that differ between two names. */
    private static int distance(String a, String b) {
        int[] row = new int[b.length() + 1];
        for (int j = 0; j < row.length; j++) {
            row[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            int corner = row[0];
            row[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int above = row[j];
                row[j] = Math.min(Math.min(above, row[j - 1]) + 1, corner + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
                corner = above;
            }
        }
        return row[b.length()];
    }
}
