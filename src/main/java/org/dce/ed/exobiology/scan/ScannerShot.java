package org.dce.ed.exobiology.scan;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import javax.imageio.ImageIO;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * One picture of the surface scanner, placed on its planet:
 * <ol>
 * <li>the planet's edge gives the direction to its centre (the camera is a plain pinhole with Elite's FOV)</li>
 * <li>the ship's heading, refined on the scan grid, gives the turn around that direction</li>
 * <li>the scan grid lies on exact multiples of 5.625 degrees, which corrects what is left</li>
 * </ol>
 * Vectors are {@code double[3]}; rotations are {@code double[9]}, row by row, from camera to planet.
 */
final class ScannerShot {

    /** The picture cannot be placed; the message says why. */
    static final class PlacementException extends Exception {
        private static final long serialVersionUID = 1L;

        PlacementException(String message) {
            super(message);
        }
    }

    /** What a good placement adds to the edge and the ship's heading; the same for shots seconds apart. */
    record Correction(double[] turn, double stretch) {
    }

    private static final double DEG = Math.PI / 180;
    private static final double GRID = 5.625;
    private static final double GOOD_ANGLE_SIN = Math.sin(25 * DEG);
    private static final double LOWEST_ANGLE_SIN = Math.sin(12 * DEG);

    final String genus;
    final String body;
    final List<String> genusesOnBody;
    final double radius;

    private final int w;
    private final int h;
    private final int[] rgb;
    private final double focal;
    /** Screen scale: 1 at 1440 lines. */
    private final double s;
    /** The ship from the planet's centre, by Status.json, and with {@link #stretch} applied. */
    private final double[] shipAt;
    private double[] ship;
    private final double lat;
    private final double lon;
    private final double heading;

    /** Unit vector to the planet's centre, in camera axes. */
    private double[] down;
    private double stretch = 1;
    private double[] pose;
    private boolean[] isBlue;
    private float[] lines;

    double edgeKm;
    int tiles;
    double errorKm = Double.NaN;
    double matched;
    boolean usedLines;

    ScannerShot(Path base) throws IOException, PlacementException {
        JsonObject meta = json(base, ".meta.json");
        JsonObject a = json(base, ".status.json");
        boolean two = Files.exists(sibling(base, ".status-next.json"));
        JsonObject b = two ? json(base, ".status-next.json") : a;
        genus = meta.get("genus").getAsString();
        body = meta.get("body").getAsString();
        List<String> all = new ArrayList<>();
        for (JsonElement e : meta.getAsJsonArray("genusesOnBody")) {
            all.add(e.getAsString());
        }
        genusesOnBody = List.copyOf(all);
        if (!a.has("Latitude") || !b.has("Latitude")) {
            throw new PlacementException("no coordinates when it was taken");
        }
        BufferedImage image;
        try (var in = Files.newInputStream(sibling(base, ".png"))) {
            image = ImageIO.read(in);
        }
        if (image == null) {
            throw new IOException("Not a picture: " + base);
        }
        w = image.getWidth();
        h = image.getHeight();
        rgb = image.getRGB(0, 0, w, h, null, 0, w);
        focal = h / 2.0 / Math.tan(meta.get("fovSetting").getAsDouble() / 2 * DEG);
        s = h / 1440.0;
        radius = a.get("PlanetRadius").getAsDouble();
        double t = 0;
        if (two) {
            double t0 = seconds(meta, "statusWrittenUtc");
            double t1 = seconds(meta, "statusNextWrittenUtc");
            t = clamp((seconds(meta, "captureStartUtc") - 0.02 - t0) / Math.max(t1 - t0, 0.1), 0, 1.5);
        }
        double[] p0 = position(a);
        double[] p1 = position(b);
        shipAt = new double[] { p0[0] + t * (p1[0] - p0[0]), p0[1] + t * (p1[1] - p0[1]), p0[2] + t * (p1[2] - p0[2]) };
        ship = shipAt;
        double[] u = normalized(shipAt);
        lat = Math.toDegrees(Math.asin(u[2]));
        lon = Math.toDegrees(Math.atan2(u[1], u[0]));
        double h0 = a.get("Heading").getAsDouble();
        heading = h0 + Math.min(t, 1) * (mod(b.get("Heading").getAsDouble() - h0 + 180, 360) - 180);
    }

    private double[] position(JsonObject status) {
        return scaled(unit(status.get("Latitude").getAsDouble(), status.get("Longitude").getAsDouble()),
                radius + status.get("Altitude").getAsDouble());
    }

    static Path sibling(Path base, String ending) {
        return base.resolveSibling(base.getFileName() + ending);
    }

    private static JsonObject json(Path base, String ending) throws IOException {
        return JsonParser.parseString(Files.readString(sibling(base, ending), StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static double seconds(JsonObject meta, String key) {
        Instant at = Instant.parse(meta.get(key).getAsString());
        return at.getEpochSecond() + at.getNano() / 1e9;
    }

    /** Places the shot by its own scan grid. */
    void place() throws PlacementException {
        fitEdge();
        findLines();
        findHeading();
        fixToGrid();
    }

    /** For a sibling that is placed already: only what comparing with it needs. */
    void adopt(double[] placedPose, double[] placedShip) throws PlacementException {
        fitEdge();
        findLines();
        pose = placedPose;
        ship = placedShip;
    }

    /**
     * For a shot with too little blue: takes the correction from another shot of the same set, then lines the two up
     * by their terrain outlines, or failing that by the scraps of scan grid.
     */
    void placeLike(Correction like, ScannerShot other) throws PlacementException {
        fitEdge();
        findLines();
        stretch = like.stretch();
        ship = scaled(shipAt, stretch);
        double[] start = times(like.turn(), camera(heading));
        pose = start;
        matched = match(other);
        if (matched > .5) {
            return;
        }
        pose = start;
        double[][] fitted = new double[1][];
        double clarity = fitLines(fitted);
        double[] m = fitted[0];
        double trace = 0;
        for (int i = 0; i < 9; i++) {
            trace += m[i] * pose[i];
        }
        double moved = Math.toDegrees(Math.acos(clamp((trace - 1) / 2, -1, 1)));
        usedLines = clarity > 4 && moved < .8;
        if (usedLines) {
            pose = m;
        }
    }

    boolean hasEdge() {
        return down != null;
    }

    double[] pose() {
        return pose;
    }

    double[] ship() {
        return ship;
    }

    Correction correction() {
        return new Correction(times(pose, transposed(camera(heading))), stretch);
    }

    // ---- 1. the planet's edge ------------------------------------------------------------------------------

    private boolean lit(int x, int y) {
        int c = rgb[y * w + x];
        return Math.max((c >> 16) & 255, Math.max((c >> 8) & 255, c & 255)) > 42;
    }

    private void fitEdge() throws PlacementException {
        int x0 = (int) (w / 2.0 - 1020 * s);
        int x1 = Math.min(w, (int) (w / 2.0 + 980 * s));
        double cx = 0;
        double cy = 0;
        int n = 0;
        for (int y = (int) (200 * s); y < (int) (1240 * s); y += 8) {
            for (int x = Math.max(0, x0); x < x1; x += 8) {
                if (lit(x, y)) {
                    cx += x;
                    cy += y;
                    n++;
                }
            }
        }
        if (n < 200) {
            throw new PlacementException("no planet in view");
        }
        cx /= n;
        cy /= n;
        List<double[]> d = new ArrayList<>();
        int most = (int) Math.ceil(2250 * s) + 1;
        boolean[] v = new boolean[most];
        double[] px = new double[most];
        double[] py = new double[most];
        for (int k = 0; k < 1440; k++) {
            double a = k * .25 * DEG;
            int len = 0;
            for (double r = 2400 * s; r > 150 * s; r--) {
                double x = cx + r * Math.cos(a);
                double y = cy + r * Math.sin(a);
                if (x > 4 && x < w - 5 && y > 4 && y < h - 5) {
                    px[len] = x;
                    py[len] = y;
                    v[len++] = lit((int) Math.rint(x), (int) Math.rint(y));
                }
            }
            if (len < 60) {
                continue;
            }
            // the first solid run, coming in from space
            int run = 0;
            int at = -1;
            for (int i = 0; i < len; i++) {
                run += v[i] ? 1 : 0;
                if (i >= 24) {
                    run -= v[i - 24] ? 1 : 0;
                }
                if (i >= 23 && run >= 22) {
                    at = i - 23;
                    break;
                }
            }
            if (at < 6) { // none, or the planet runs off the screen here
                continue;
            }
            for (int i = 0; i < 6; i++) {
                if (v[at + i]) {
                    at += i;
                    break;
                }
            }
            d.add(ray(px[at], py[at]));
        }
        if (d.size() < 100) {
            throw new PlacementException("too little of the planet's edge in view");
        }
        Random random = new Random(1);
        int bestCount = 0;
        double[] dir = null;
        double c = 0;
        for (int i = 0; i < 400; i++) { // random triples, so the display's lines and stars drop out
            double[] p = d.get(random.nextInt(d.size()));
            double[] q = d.get(random.nextInt(d.size()));
            double[] r = d.get(random.nextInt(d.size()));
            double[] m = solve(new double[][] { p.clone(), q.clone(), r.clone() }, new double[] { 1, 1, 1 });
            if (m == null) {
                continue;
            }
            double mc = 1 / norm(m);
            double[] md = scaled(m, mc);
            int count = countNear(d, md, mc);
            if (count > bestCount) {
                bestCount = count;
                dir = md;
                c = mc;
            }
        }
        if (dir == null) {
            throw new PlacementException("the planet's edge does not fit");
        }
        for (int i = 0; i < 12; i++) {
            double[][] ata = new double[3][3];
            double[] atb = new double[3];
            for (double[] p : d) {
                if (near(p, dir, c)) {
                    for (int r = 0; r < 3; r++) {
                        atb[r] += p[r];
                        for (int q = 0; q < 3; q++) {
                            ata[r][q] += p[r] * p[q];
                        }
                    }
                }
            }
            double[] m = solve(ata, atb);
            if (m == null) {
                break;
            }
            c = 1 / norm(m);
            dir = scaled(m, c);
        }
        double seen = Math.sqrt(Math.max(0, 1 - c * c));
        edgeKm = (norm(shipAt) * seen - radius) / 1000;
        if (countNear(d, dir, c) < 100 || Math.abs(edgeKm) > .02 * radius / 1000) {
            throw new PlacementException(String.format(java.util.Locale.ROOT,
                    "the planet's edge does not fit (off by %.1f km)", edgeKm));
        }
        down = dir;
        // Ground above or below Elite's radius makes the planet look larger or smaller. That is handled as a change
        // of distance: the edge gives a first value, the scan grid a better one.
        stretch = radius / seen / norm(shipAt);
        ship = scaled(shipAt, stretch);
    }

    private static boolean near(double[] p, double[] dir, double c) {
        return Math.abs(Math.acos(clamp(dot(p, dir), -1, 1)) - Math.acos(Math.min(1, c))) < .25 * DEG;
    }

    private static int countNear(List<double[]> d, double[] dir, double c) {
        int n = 0;
        for (double[] p : d) {
            n += near(p, dir, c) ? 1 : 0;
        }
        return n;
    }

    private double[] ray(double x, double y) {
        return normalized(new double[] { (x - w / 2.0) / focal, -(y - h / 2.0) / focal, 1 });
    }

    // ---- 2 and 3. heading and scan grid --------------------------------------------------------------------

    /** Camera-to-planet rotation, given the compass direction of the screen centre. */
    private double[] camera(double headingDeg) {
        double[] u = normalized(ship);
        double flat = Math.hypot(u[0], u[1]);
        double[] east = { -u[1] / flat, u[0] / flat, 0 };
        double[] north = cross(u, east);
        double[] t = normalized(new double[] { -down[2] * down[0], -down[2] * down[1], 1 - down[2] * down[2] });
        double cos = Math.cos(headingDeg * DEG);
        double sin = Math.sin(headingDeg * DEG);
        double[] to = new double[3];
        for (int i = 0; i < 3; i++) {
            to[i] = cos * north[i] + sin * east[i];
        }
        double[][] planet = { scaled(u, -1), to, cross(u, to) };
        double[][] cam = { down, t, cross(down, t) };
        double[] m = new double[9];
        for (int k = 0; k < 3; k++) {
            for (int i = 0; i < 3; i++) {
                for (int j = 0; j < 3; j++) {
                    m[i * 3 + j] += planet[k][i] * cam[k][j];
                }
            }
        }
        return m;
    }

    /** Where a point of the ground is on the screen. {@code out}: x, y, sine of the viewing angle. */
    private boolean project(double[] m, double ux, double uy, double uz, double[] out) {
        double dx = ux * radius - ship[0];
        double dy = uy * radius - ship[1];
        double dz = uz * radius - ship[2];
        double cz = dx * m[2] + dy * m[5] + dz * m[8];
        double z = Math.max(cz, 1);
        double x = w / 2.0 + focal * (dx * m[0] + dy * m[3] + dz * m[6]) / z;
        double y = h / 2.0 - focal * (dx * m[1] + dy * m[4] + dz * m[7]) / z;
        double sin = -(dx * ux + dy * uy + dz * uz) / Math.sqrt(dx * dx + dy * dy + dz * dz);
        out[0] = x;
        out[1] = y;
        out[2] = sin;
        return cz > 1 && x > 2 && x < w - 3 && y > 2 && y < h - 3 && sin > LOWEST_ANGLE_SIN;
    }

    private void findLines() {
        int n = w * h;
        float[] g = new float[n];
        isBlue = new boolean[n];
        for (int i = 0; i < n; i++) {
            int c = rgb[i];
            int blue = c & 255;
            int green = (c >> 8) & 255;
            g[i] = green;
            isBlue[i] = blue > 1.12f * ((c >> 16) & 255) && blue > 70 && green > 45;
        }
        float[] fine = box(g, w, h, 1);
        float[] wide = box(g, w, h, 7);
        for (int i = 0; i < n; i++) {
            fine[i] = isBlue[i] ? Math.max(-12, Math.min(25, fine[i] - wide[i])) : 0;
        }
        lines = fine;
    }

    private double sample(float[] a, double x, double y) {
        x = clamp(x, 0, w - 1.01);
        y = clamp(y, 0, h - 1.01);
        int xi = (int) x;
        int yi = (int) y;
        double fx = x - xi;
        double fy = y - yi;
        int i = yi * w + xi;
        return a[i] * (1 - fx) * (1 - fy) + a[i + 1] * fx * (1 - fy) + a[i + w] * (1 - fx) * fy + a[i + w + 1] * fx * fy;
    }

    private void findHeading() {
        double tilt = Math.acos(clamp(down[2], -1, 1));
        // A ship pointing almost straight down has a vague heading, so search further.
        double reach = Math.min(40, 1.5 + .5 / Math.max(Math.sin(tilt), .02));
        float[] soft = box(lines, w, h, 1);
        int n = 300;
        double cl = Math.max(Math.cos(lat * DEG), .1);
        double[] units = new double[n * n * 3];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                double[] u = unit(lat - (-18 + 36.0 * i / (n - 1)), lon + (-18 + 36.0 * j / (n - 1)) / cl);
                System.arraycopy(u, 0, units, (i * n + j) * 3, 3);
            }
        }
        double best = heading;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (double a = -reach; a <= reach + .01; a += .2) {
            double q = headingScore(heading + a, units, n, soft);
            if (q > bestScore) {
                bestScore = q;
                best = heading + a;
            }
        }
        double middle = best;
        bestScore = Double.NEGATIVE_INFINITY;
        for (int k = -4; k <= 4; k++) {
            double q = headingScore(middle + k * .05, units, n, soft);
            if (q > bestScore) {
                bestScore = q;
                best = middle + k * .05;
            }
        }
        pose = camera(best);
    }

    private double headingScore(double at, double[] units, int n, float[] soft) {
        double[] m = camera(at);
        double[] rowSum = new double[n];
        double[] colSum = new double[n];
        int[] rows = new int[n];
        int[] cols = new int[n];
        double[] o = new double[3];
        for (int i = 0, k = 0; i < n; i++) {
            for (int j = 0; j < n; j++, k += 3) {
                if (project(m, units[k], units[k + 1], units[k + 2], o)) {
                    double q = sample(soft, o[0], o[1]);
                    rowSum[i] += q;
                    colSum[j] += q;
                    rows[i]++;
                    cols[j]++;
                }
            }
        }
        return variance(rowSum, rows) + variance(colSum, cols);
    }

    private static double variance(double[] sum, int[] count) {
        double a = 0;
        double b = 0;
        int n = 0;
        for (int i = 0; i < sum.length; i++) {
            if (count[i] > 60) {
                double v = sum[i] / count[i];
                a += v;
                b += v * v;
                n++;
            }
        }
        return n == 0 ? 0 : b / n - a / n * (a / n);
    }

    /** One tile of the view: how far the grid lines fall from exact multiples, in km north and east (NaN: not seen). */
    private record Tile(double lat, double lon, double north, double east) {
    }

    private List<Tile> gridOffsets(double window) {
        double km = radius * DEG / 1000;
        int n = 240;
        double[] t = new double[n];
        for (int i = 0; i < n; i++) {
            t[i] = -4.5 + 9.0 * i / (n - 1);
        }
        List<Tile> out = new ArrayList<>();
        double[] la = new double[n];
        double[] lo = new double[n];
        double[] o = new double[3];
        for (int a = -48; a <= 48; a += 6) {
            if (Math.abs(lat + a) > 62) {
                continue;
            }
            for (int b = -60; b <= 60; b += 6) {
                for (int i = 0; i < n; i++) {
                    la[i] = lat + a - t[i];
                    lo[i] = lon + b + t[i];
                }
                int seen = 0;
                for (int i = 0; i < n; i += 16) {
                    for (int j = 0; j < n; j += 16) {
                        double[] u = unit(la[i], lo[j]);
                        seen += project(pose, u[0], u[1], u[2], o) ? 1 : 0;
                    }
                }
                if (seen < .9 * 225) {
                    continue;
                }
                double[] rowSum = new double[n];
                double[] colSum = new double[n];
                int[] rows = new int[n];
                int[] cols = new int[n];
                int total = 0;
                for (int i = 0; i < n; i++) {
                    for (int j = 0; j < n; j++) {
                        double[] u = unit(la[i], lo[j]);
                        if (project(pose, u[0], u[1], u[2], o) && isBlue[(int) o[1] * w + (int) o[0]]) {
                            double q = sample(lines, o[0], o[1]);
                            rowSum[i] += q;
                            colSum[j] += q;
                            rows[i]++;
                            cols[j]++;
                            total++;
                        }
                    }
                }
                if (total < .4 * n * n) {
                    continue;
                }
                double north = lineOffset(rowSum, rows, la, window) * km;
                double east = lineOffset(colSum, cols, lo, window) * km * Math.cos((lat + a) * DEG);
                out.add(new Tile(lat + a, lon + b, north, east));
            }
        }
        return out;
    }

    private static double lineOffset(double[] sum, int[] count, double[] at, double window) {
        int n = sum.length;
        double[] values = new double[n];
        int ok = 0;
        int near = 0;
        int best = -1;
        for (int i = 0; i < n; i++) {
            if (count[i] <= 72) {
                continue;
            }
            double v = sum[i] / count[i];
            values[ok++] = v;
            if (Math.abs(phase(at[i])) < window) {
                near++;
                if (best < 0 || v > sum[best] / count[best]) {
                    best = i;
                }
            }
        }
        if (ok < 40 || near < 10) {
            return Double.NaN;
        }
        double med = median(values, ok);
        for (int i = 0; i < ok; i++) {
            values[i] = Math.abs(values[i] - med);
        }
        double spread = 1.48 * median(values, ok) + 1e-6;
        return (sum[best] / count[best] - med) / spread > 5 ? phase(at[best]) : Double.NaN;
    }

    private static double phase(double degrees) {
        return mod(degrees + GRID / 2, GRID) - GRID / 2;
    }

    /** Where the line of sight through a screen point meets the ground. */
    private double[] ground(double[] m, double x, double y, double[] from) {
        double[] d = turned(m, ray(x, y));
        double b = dot(d, from);
        double k = -b - Math.sqrt(Math.max(b * b - (dot(from, from) - radius * radius), 0));
        return new double[] { from[0] + d[0] * k, from[1] + d[1] * k, from[2] + d[2] * k };
    }

    private void fixToGrid() throws PlacementException {
        for (int round = 0; round < 3; round++) {
            List<Tile> found = gridOffsets(round == 0 ? .6 : .35);
            int n = found.size() * 2;
            double[] e = new double[n];
            double[][] j = new double[n][4];
            boolean[] ok = new boolean[n];
            int count = 0;
            double[] o = new double[3];
            for (int i = 0; i < found.size(); i++) {
                Tile t = found.get(i);
                e[2 * i] = t.north();
                e[2 * i + 1] = t.east();
                double[] u = unit(t.lat(), t.lon());
                project(pose, u[0], u[1], u[2], o);
                double[] east = { -Math.sin(t.lon() * DEG), Math.cos(t.lon() * DEG), 0 };
                double[] north = cross(u, east);
                double[] g0 = ground(pose, o[0], o[1], ship);
                for (int k = 0; k < 4; k++) {
                    double[] g;
                    double per;
                    if (k < 3) {
                        double[] r = new double[3];
                        r[k] = 1e-4;
                        g = ground(times(rotation(r), pose), o[0], o[1], ship);
                        per = 1e-4 * 1000;
                    } else { // and 0.1% more distance
                        g = ground(pose, o[0], o[1], scaled(ship, 1.001));
                        per = 1000;
                    }
                    double[] dg = { (g[0] - g0[0]) / per, (g[1] - g0[1]) / per, (g[2] - g0[2]) / per };
                    j[2 * i][k] = dot(dg, north);
                    j[2 * i + 1][k] = dot(dg, east);
                }
            }
            for (int i = 0; i < n; i++) {
                ok[i] = !Double.isNaN(e[i]);
                count += ok[i] ? 1 : 0;
            }
            if (count < 8) {
                break;
            }
            double[] x = new double[4];
            for (int pass = 0; pass < 5; pass++) {
                x = leastSquares(j, e, ok);
                double[] left = new double[n];
                double[] used = new double[n];
                int m = 0;
                for (int i = 0; i < n; i++) {
                    left[i] = Math.abs(e[i] + j[i][0] * x[0] + j[i][1] * x[1] + j[i][2] * x[2] + j[i][3] * x[3]);
                    if (ok[i]) {
                        used[m++] = left[i];
                    }
                }
                double limit = Math.max(1, 3 * median(used, m));
                for (int i = 0; i < n; i++) {
                    ok[i] = !Double.isNaN(e[i]) && left[i] < limit;
                }
            }
            pose = times(rotation(new double[] { x[0], x[1], x[2] }), pose);
            stretch *= 1 + x[3] / 1000;
            ship = scaled(shipAt, stretch);
        }
        List<Double> off = new ArrayList<>();
        for (Tile t : gridOffsets(.6)) {
            double e = Math.hypot(t.north(), t.east());
            if (!Double.isNaN(e)) {
                off.add(e);
            }
        }
        tiles = off.size();
        if (tiles < 4) {
            throw new PlacementException("too little of the scan grid in view to place it");
        }
        errorKm = median(off.stream().mapToDouble(Double::doubleValue).toArray(), tiles);
        if (errorKm > .004 * radius / 1000) {
            throw new PlacementException(String.format(java.util.Locale.ROOT,
                    "it could not be placed accurately (%.1f km)", errorKm));
        }
    }

    /** Solves j x = -e for the rows in use; few tiles hardly show the distance (x[3]), so it is held near the edge's. */
    private static double[] leastSquares(double[][] j, double[] e, boolean[] use) {
        double[] size = new double[4];
        size[3] = 1;
        for (int i = 0; i < e.length; i++) {
            for (int k = 0; use[i] && k < 4; k++) {
                size[k] += j[i][k] * j[i][k];
            }
        }
        for (int k = 0; k < 4; k++) {
            size[k] = Math.max(Math.sqrt(size[k]), 1e-9);
        }
        double[][] a = new double[4][4];
        double[] b = new double[4];
        a[3][3] = 1 / (size[3] * size[3]);
        for (int i = 0; i < e.length; i++) {
            if (use[i]) {
                for (int r = 0; r < 4; r++) {
                    b[r] -= j[i][r] / size[r] * e[i];
                    for (int c = 0; c < 4; c++) {
                        a[r][c] += j[i][r] / size[r] * j[i][c] / size[c];
                    }
                }
            }
        }
        for (int k = 0; k < 4; k++) {
            a[k][k] += 1e-12;
        }
        double[] x = solve(a, b);
        if (x == null) {
            return new double[4];
        }
        for (int k = 0; k < 4; k++) {
            x[k] /= size[k];
        }
        return x;
    }

    // ---- placing by another shot ---------------------------------------------------------------------------

    /** Turns a pose in small steps around three axes for as long as the score rises. */
    private interface Score {
        double of(double[] m);
    }

    private static double climb(double[][] m, double best, double step, int rounds, double[][] axes, Score score) {
        for (int i = 0; i < rounds; i++) {
            double was = best;
            for (double[] axis : axes) {
                for (int sign = 1; sign >= -1; sign -= 2) {
                    double[] turn = rotation(scaled(axis, sign * step * DEG));
                    double[] next = times(turn, m[0]);
                    double q = score.of(next);
                    while (q > best) {
                        m[0] = next;
                        best = q;
                        next = times(turn, m[0]);
                        q = score.of(next);
                    }
                }
            }
            if (best == was) {
                break;
            }
        }
        return best;
    }

    private double[][] turnAxes() {
        double[] u = normalized(ship);
        double[] e = normalized(cross(new double[] { 0, 0, 1 }, u));
        return new double[][] { u, e, cross(u, e) };
    }

    private double lineScore(double[] m, double[] units, float[] soft) {
        double sum = 0;
        int n = 0;
        double[] o = new double[3];
        for (int k = 0; k < units.length; k += 3) {
            if (project(m, units[k], units[k + 1], units[k + 2], o) && isBlue[(int) o[1] * w + (int) o[0]]) {
                sum += sample(soft, o[0], o[1]);
                n++;
            }
        }
        return n > 300 ? sum / n : -99;
    }

    /**
     * Lays the whole grid on the picture and turns it until it fits; works on scattered scraps of blue. Returns how
     * clearly it fits: the score there against the scores with the grid turned 1 to 2.5 degrees away.
     */
    private double fitLines(double[][] result) {
        double[] all = new double[3 * 200_000];
        int n = 0;
        for (int k = 0; k < 64; k++) {
            double line = -180 + k * GRID;
            for (int i = 0; i <= 520; i++) {
                n = addVisible(all, n, unit(-65 + i * .25, line));
            }
            if (Math.abs(line) < 65) {
                for (int i = 0; i < 1440; i++) {
                    n = addVisible(all, n, unit(line, -180 + i * .25));
                }
            }
        }
        double[] units = Arrays.copyOf(all, n);
        double[][] axes = turnAxes();
        float[] wide = box(lines, w, h, 2);
        double best = Double.NEGATIVE_INFINITY;
        double[][] m = new double[1][];
        for (int i = -6; i <= 6; i++) {
            double[] at = times(rotation(scaled(axes[0], i * .1 * DEG)), pose);
            double q = lineScore(at, units, wide);
            if (q > best) {
                best = q;
                m[0] = at;
            }
        }
        for (double step : new double[] { .1, .05 }) {
            best = climb(m, lineScore(m[0], units, wide), step, 8, axes, t -> lineScore(t, units, wide));
        }
        float[] soft = box(lines, w, h, 1);
        for (double step : new double[] { .02, .01 }) {
            best = climb(m, lineScore(m[0], units, soft), step, 8, axes, t -> lineScore(t, units, soft));
        }
        double a = 0;
        double b = 0;
        int count = 0;
        for (double[] axis : axes) {
            for (double off : new double[] { -2.5, -2, -1.5, -1, 1, 1.5, 2, 2.5 }) {
                double q = lineScore(times(rotation(scaled(axis, off * DEG)), m[0]), units, soft);
                a += q;
                b += q * q;
                count++;
            }
        }
        result[0] = m[0];
        double mean = a / count;
        return (best - mean) / (Math.sqrt(Math.max(0, b / count - mean * mean)) + 1e-6);
    }

    private int addVisible(double[] all, int n, double[] u) {
        if (dot(u, ship) <= radius) {
            return n;
        }
        System.arraycopy(u, 0, all, n, 3);
        return n + 3;
    }

    /**
     * Blue against red, smoothed, with the scanner's drawing cut out. Every filter colours the ground by the same
     * terrain outlines, only with other colours, so two shots match strongly (positive or negative).
     */
    private float[] groundColour(boolean[] readable) {
        float[] c = new float[w * h];
        float[] n = new float[w * h];
        for (int i = 0; i < c.length; i++) {
            if (readable[i]) {
                int p = rgb[i];
                int r = (p >> 16) & 255;
                int b = p & 255;
                c[i] = (b - r) / (r + ((p >> 8) & 255) + b + 30f);
                n[i] = 1;
            }
        }
        c = box(c, w, h, 3);
        n = box(n, w, h, 3);
        for (int i = 0; i < c.length; i++) {
            c[i] /= Math.max(n[i], .01f);
        }
        return c;
    }

    /** Turns this shot until its terrain outlines lie on those of a well placed one. Returns the match, 0 to 1. */
    private double match(ScannerShot other) {
        double[][] axes = turnAxes();
        double[] u = axes[0];
        double reach = Math.tan(Math.acos(radius / norm(ship)) * .75);
        boolean[] ok = readable();
        float[] mine = groundColour(ok);
        boolean[] ok2 = other.readable();
        float[] theirs = other.groundColour(ok2);
        int n = 220;
        double[] units = new double[n * n * 3];
        double[] ref = new double[n * n];
        double[] o = new double[3];
        int count = 0;
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                double a = -1 + 2.0 * j / (n - 1);
                double b = -1 + 2.0 * i / (n - 1);
                if (Math.hypot(a, b) >= 1) {
                    continue;
                }
                double[] p = new double[3];
                for (int k = 0; k < 3; k++) {
                    p[k] = u[k] + reach * (a * axes[1][k] + b * axes[2][k]);
                }
                p = normalized(p);
                if (other.project(other.pose, p[0], p[1], p[2], o) && ok2[(int) o[1] * w + (int) o[0]]) {
                    System.arraycopy(p, 0, units, count * 3, 3);
                    ref[count++] = other.sample(theirs, o[0], o[1]);
                }
            }
        }
        int points = count;
        Score score = m -> {
            double[] at = new double[3];
            double sa = 0;
            double sb = 0;
            double saa = 0;
            double sbb = 0;
            double sab = 0;
            int c = 0;
            for (int i = 0; i < points; i++) {
                if (project(m, units[i * 3], units[i * 3 + 1], units[i * 3 + 2], at)
                        && ok[(int) at[1] * w + (int) at[0]]) {
                    double a = sample(mine, at[0], at[1]);
                    double b = ref[i];
                    sa += a;
                    sb += b;
                    saa += a * a;
                    sbb += b * b;
                    sab += a * b;
                    c++;
                }
            }
            if (c <= 2000) {
                return 0;
            }
            double va = saa - sa * sa / c;
            double vb = sbb - sb * sb / c;
            return va <= 0 || vb <= 0 ? 0 : Math.abs((sab - sa * sb / c) / Math.sqrt(va * vb));
        };
        double[][] m = { pose };
        double best = -1;
        for (int i = -5; i <= 5; i++) {
            double[] at = times(rotation(scaled(u, i * .2 * DEG)), pose);
            double q = score.of(at);
            if (q > best) {
                best = q;
                m[0] = at;
            }
        }
        for (double step : new double[] { .2, .1, .05, .02 }) {
            best = climb(m, best, step, 10, axes, score);
        }
        pose = m[0];
        return best;
    }

    // ---- colours to map ------------------------------------------------------------------------------------

    /** Everywhere but the scanner's texts. */
    private boolean[] readable() {
        boolean[] ok = new boolean[w * h];
        Arrays.fill(ok, true);
        int[][] texts = { { -1170, 40, -470, 120 }, { 420, 40, 1150, 380 }, { -290, 185, 290, 300 },
                { -1170, 460, -930, 1010 }, { 870, 460, 1150, 1130 }, { -1170, 1190, -390, 1400 },
                { 760, 1190, 1150, 1400 } };
        for (int[] t : texts) {
            int x0 = Math.max(0, (int) (w / 2.0 + t[0] * s));
            int x1 = Math.min(w, (int) (w / 2.0 + t[2] * s));
            for (int y = (int) (t[1] * s); y < Math.min(h, (int) (t[3] * s)); y++) {
                if (x1 > x0) {
                    Arrays.fill(ok, y * w + x0, y * w + x1, false);
                }
            }
        }
        return ok;
    }

    /** The genus colour; under the scanner's own circles and lines, what surrounds them. */
    private boolean[] blue() {
        // the line from the screen centre to the planet's centre, and the dot at its end
        double ex = focal * down[0] / down[2];
        double ey = -focal * down[1] / down[2];
        double len = Math.max(ex * ex + ey * ey, 1);
        int n = w * h;
        float[] good = new float[n];
        float[] hit = new float[n];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                double dx = x - w / 2.0;
                double dy = y - h / 2.0;
                double r = Math.hypot(dx, dy) / s;
                double t = clamp((dx * ex + dy * ey) / len, 0, 1);
                boolean thin = Math.abs(r - 58) < 5 || Math.abs(r - 281) < 4 || Math.abs(r - 302) < 5
                        || Math.hypot(dx - t * ex, dy - t * ey) < 5 * s || Math.hypot(dx - ex, dy - ey) < 17 * s;
                if (!thin) {
                    good[y * w + x] = 1;
                    hit[y * w + x] = isBlue[y * w + x] ? 1 : 0;
                }
            }
        }
        float[] share = box(hit, w, h, (int) (11 * s));
        float[] around = box(good, w, h, (int) (11 * s));
        boolean[] out = new boolean[n];
        for (int i = 0; i < n; i++) {
            out[i] = good[i] > 0 ? isBlue[i] : share[i] / Math.max(around[i], 1e-3f) > .5f;
        }
        return out;
    }

    /** The planet by {@code step} degrees: 0 unseen, 1/2 no/yes at a low angle, 3/4 no/yes at a good angle. */
    byte[] toMap(double step) {
        int rows = (int) Math.round(180 / step);
        int cols = 2 * rows;
        boolean[] blue = blue();
        boolean[] readable = readable();
        byte[] out = new byte[rows * cols];
        double reach = Math.toDegrees(Math.acos(radius / norm(ship)));
        double[] cosLon = new double[cols];
        double[] sinLon = new double[cols];
        for (int c = 0; c < cols; c++) {
            double a = (-180 + (c + .5) * step) * DEG;
            cosLon[c] = Math.cos(a);
            sinLon[c] = Math.sin(a);
        }
        double[] o = new double[3];
        for (int r = 0; r < rows; r++) {
            double la = 90 - (r + .5) * step;
            if (Math.abs(la - lat) >= reach) {
                continue;
            }
            double cos = Math.cos(la * DEG);
            double sin = Math.sin(la * DEG);
            for (int c = 0; c < cols; c++) {
                if (project(pose, cos * cosLon[c], cos * sinLon[c], sin, o)) {
                    int i = (int) Math.rint(o[1]) * w + (int) Math.rint(o[0]);
                    if (readable[i]) {
                        out[r * cols + c] = (byte) (1 + (blue[i] ? 1 : 0) + (o[2] >= GOOD_ANGLE_SIN ? 2 : 0));
                    }
                }
            }
        }
        return out;
    }

    // ---- small tools ---------------------------------------------------------------------------------------

    /** Mean over a (2r+1) square; the edge pixels repeat outside the picture. */
    static float[] box(float[] a, int w, int h, int r) {
        int n = 2 * r + 1;
        float[] across = new float[w * h];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            double sum = 0;
            for (int x = -r; x <= r; x++) {
                sum += a[row + Math.max(0, Math.min(w - 1, x))];
            }
            for (int x = 0; x < w; x++) {
                across[row + x] = (float) sum;
                sum += a[row + Math.min(w - 1, x + r + 1)] - a[row + Math.max(0, x - r)];
            }
        }
        float[] out = new float[w * h];
        double[] sum = new double[w];
        for (int y = -r; y <= r; y++) {
            int row = Math.max(0, Math.min(h - 1, y)) * w;
            for (int x = 0; x < w; x++) {
                sum[x] += across[row + x];
            }
        }
        for (int y = 0; y < h; y++) {
            int in = Math.min(h - 1, y + r + 1) * w;
            int gone = Math.max(0, y - r) * w;
            for (int x = 0; x < w; x++) {
                out[y * w + x] = (float) (sum[x] / (n * n));
                sum[x] += across[in + x] - across[gone + x];
            }
        }
        return out;
    }

    private static double median(double[] values, int count) {
        double[] v = Arrays.copyOf(values, count);
        Arrays.sort(v);
        return count == 0 ? 0 : (v[(count - 1) / 2] + v[count / 2]) / 2;
    }

    /** Gaussian elimination; changes its arguments. Null when there is no single answer. */
    private static double[] solve(double[][] a, double[] b) {
        int n = b.length;
        for (int c = 0; c < n; c++) {
            int p = c;
            for (int r = c + 1; r < n; r++) {
                if (Math.abs(a[r][c]) > Math.abs(a[p][c])) {
                    p = r;
                }
            }
            if (Math.abs(a[p][c]) < 1e-14) {
                return null;
            }
            double[] row = a[p];
            a[p] = a[c];
            a[c] = row;
            double v = b[p];
            b[p] = b[c];
            b[c] = v;
            for (int r = c + 1; r < n; r++) {
                double f = a[r][c] / a[c][c];
                b[r] -= f * b[c];
                for (int k = c; k < n; k++) {
                    a[r][k] -= f * a[c][k];
                }
            }
        }
        double[] x = new double[n];
        for (int r = n - 1; r >= 0; r--) {
            double v = b[r];
            for (int k = r + 1; k < n; k++) {
                v -= a[r][k] * x[k];
            }
            x[r] = v / a[r][r];
        }
        return x;
    }

    private static double[] unit(double latDeg, double lonDeg) {
        double c = Math.cos(latDeg * DEG);
        return new double[] { c * Math.cos(lonDeg * DEG), c * Math.sin(lonDeg * DEG), Math.sin(latDeg * DEG) };
    }

    private static double[] rotation(double[] v) {
        double t = norm(v);
        if (t < 1e-12) {
            return new double[] { 1, 0, 0, 0, 1, 0, 0, 0, 1 };
        }
        double x = v[0] / t;
        double y = v[1] / t;
        double z = v[2] / t;
        double c = Math.cos(t);
        double s = Math.sin(t);
        double k = 1 - c;
        return new double[] { c + x * x * k, x * y * k - z * s, x * z * k + y * s, y * x * k + z * s, c + y * y * k,
                y * z * k - x * s, z * x * k - y * s, z * y * k + x * s, c + z * z * k };
    }

    private static double[] times(double[] a, double[] b) {
        double[] m = new double[9];
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                m[i * 3 + j] = a[i * 3] * b[j] + a[i * 3 + 1] * b[3 + j] + a[i * 3 + 2] * b[6 + j];
            }
        }
        return m;
    }

    private static double[] transposed(double[] m) {
        return new double[] { m[0], m[3], m[6], m[1], m[4], m[7], m[2], m[5], m[8] };
    }

    private static double[] turned(double[] m, double[] v) {
        return new double[] { m[0] * v[0] + m[1] * v[1] + m[2] * v[2], m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
                m[6] * v[0] + m[7] * v[1] + m[8] * v[2] };
    }

    private static double[] cross(double[] a, double[] b) {
        return new double[] { a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0] };
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    private static double norm(double[] a) {
        return Math.sqrt(dot(a, a));
    }

    private static double[] scaled(double[] a, double k) {
        return new double[] { a[0] * k, a[1] * k, a[2] * k };
    }

    private static double[] normalized(double[] a) {
        return scaled(a, 1 / norm(a));
    }

    private static double clamp(double v, double low, double high) {
        return Math.max(low, Math.min(high, v));
    }

    private static double mod(double a, double n) {
        double r = a % n;
        return r < 0 ? r + n : r;
    }
}
