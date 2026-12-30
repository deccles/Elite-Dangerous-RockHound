package org.dce.ed.exobiology;

import java.awt.image.BufferedImage;
import java.awt.image.Raster;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import javax.imageio.ImageIO;

/**
 * Where one genus can grow on a planet, read from the surface scanner's colours: a latitude/longitude picture of
 * the whole body, north at the top and longitude -180 at the left (written by {@code Build-Maps.py}).
 */
public final class GenusPatchMap {

    public static final int UNSEEN = 0;
    public static final int ABSENT = 1;
    public static final int PRESENT = 2;
    /** Present and well inside a patch: a safe place to send the commander. */
    public static final int PRESENT_INSIDE = 3;

    private static final int BLOCK = 32;

    /** Nearest place to look, or where the commander already stands in a patch. */
    public record Target(double lat, double lon, boolean here) {
    }

    private final int width;
    private final int height;
    private final double radiusM;
    /** Only the rows and columns that were seen are kept. */
    private final int top;
    private final int left;
    private final int rows;
    private final int cols;
    private final byte[] cells;
    private final int blockCols;
    private final byte[] blockBest;

    GenusPatchMap(int width, int height, double radiusM, byte[] all) {
        this.width = width;
        this.height = height;
        this.radiusM = radiusM;
        int y0 = height;
        int y1 = -1;
        int x0 = width;
        int x1 = -1;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (all[y * width + x] != UNSEEN) {
                    y0 = Math.min(y0, y);
                    y1 = y;
                    x0 = Math.min(x0, x);
                    x1 = Math.max(x1, x);
                }
            }
        }
        this.top = y1 < 0 ? 0 : y0;
        this.left = y1 < 0 ? 0 : x0;
        this.rows = y1 < 0 ? 0 : y1 - y0 + 1;
        this.cols = y1 < 0 ? 0 : x1 - x0 + 1;
        this.cells = new byte[rows * cols];
        this.blockCols = (cols + BLOCK - 1) / BLOCK;
        this.blockBest = new byte[blockCols * ((rows + BLOCK - 1) / BLOCK)];
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                byte v = all[(top + r) * width + left + c];
                cells[r * cols + c] = v;
                int b = r / BLOCK * blockCols + c / BLOCK;
                blockBest[b] = (byte) Math.max(blockBest[b], v);
            }
        }
    }

    public static GenusPatchMap read(Path png, double radiusM) throws IOException {
        BufferedImage image;
        try (var in = Files.newInputStream(png)) {
            image = ImageIO.read(in);
        }
        if (image == null || image.getRaster().getNumBands() != 1 || image.getWidth() != 2 * image.getHeight()) {
            throw new IOException("Not a patch map: " + png);
        }
        Raster raster = image.getRaster();
        int w = image.getWidth();
        int h = image.getHeight();
        byte[] all = new byte[w * h];
        int[] line = new int[w];
        for (int y = 0; y < h; y++) {
            raster.getSamples(0, y, w, 1, 0, line);
            for (int x = 0; x < w; x++) {
                all[y * w + x] = (byte) Math.min(PRESENT_INSIDE, line[x]);
            }
        }
        return new GenusPatchMap(w, h, radiusM, all);
    }

    public int at(double lat, double lon) {
        int r = (int) Math.floor((90.0 - lat) / 180.0 * height) - top;
        int c = Math.floorMod((int) Math.floor((lon + 180.0) / 360.0 * width), width) - left;
        return r < 0 || r >= rows || c < 0 || c >= cols ? UNSEEN : cells[r * cols + c];
    }

    /** The closest spot well inside a patch, else the closest spot in any patch, else null. */
    public Target nearest(double lat, double lon) {
        if (at(lat, lon) >= PRESENT) {
            return new Target(lat, lon, true);
        }
        Target t = nearest(lat, lon, PRESENT_INSIDE);
        return t != null ? t : nearest(lat, lon, PRESENT);
    }

    private Target nearest(double lat, double lon, int wanted) {
        double[] from = unit(lat, lon);
        int n = blockBest.length;
        double[] reach = new double[n];
        Integer[] order = new Integer[n];
        int count = 0;
        double blockAngle = Math.toRadians(180.0 / height * BLOCK) * 0.75; // over half a block's diagonal
        for (int b = 0; b < n; b++) {
            if (blockBest[b] >= wanted) {
                double[] u = unit(latOf(b / blockCols * BLOCK + BLOCK / 2), lonOf(b % blockCols * BLOCK + BLOCK / 2));
                reach[b] = angle(from, u) - blockAngle;
                order[count++] = b;
            }
        }
        Arrays.sort(order, 0, count, (a, b) -> Double.compare(reach[a], reach[b]));
        double best = Double.MAX_VALUE;
        int bestCell = -1;
        for (int i = 0; i < count && reach[order[i]] < best; i++) {
            int r0 = order[i] / blockCols * BLOCK;
            int c0 = order[i] % blockCols * BLOCK;
            for (int r = r0; r < Math.min(rows, r0 + BLOCK); r++) {
                for (int c = c0; c < Math.min(cols, c0 + BLOCK); c++) {
                    if (cells[r * cols + c] >= wanted) {
                        double d = angle(from, unit(latOf(r), lonOf(c)));
                        if (d < best) {
                            best = d;
                            bestCell = r * cols + c;
                        }
                    }
                }
            }
        }
        return bestCell < 0 ? null : new Target(latOf(bestCell / cols), lonOf(bestCell % cols), false);
    }

    public double radiusM() {
        return radiusM;
    }

    private double latOf(int row) {
        return 90.0 - (top + row + 0.5) * 180.0 / height;
    }

    private double lonOf(int col) {
        return -180.0 + (left + col + 0.5) * 360.0 / width;
    }

    private static double[] unit(double lat, double lon) {
        double la = Math.toRadians(lat);
        double lo = Math.toRadians(lon);
        return new double[] { Math.cos(la) * Math.cos(lo), Math.cos(la) * Math.sin(lo), Math.sin(la) };
    }

    private static double angle(double[] a, double[] b) {
        double x = a[0] - b[0];
        double y = a[1] - b[1];
        double z = a[2] - b[2];
        return 2.0 * Math.asin(Math.min(1.0, Math.sqrt(x * x + y * y + z * z) / 2.0));
    }
}
