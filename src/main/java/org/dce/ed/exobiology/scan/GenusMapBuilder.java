package org.dce.ed.exobiology.scan;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import javax.imageio.ImageIO;

import org.dce.ed.exobiology.GenusPatchStore;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Turns one set of scanner shots (one per genus) into the maps the ExoBio tab shows. In {@code <maps>/<planet>/}:
 * {@code map.json}, and {@code <Genus>.png} covering the whole planet at 0.05 degrees a pixel, north at the top and
 * longitude -180 at the left. Pixels: 0 not seen, 1 not here, 2 grows here, 3 grows here and well inside a patch, or
 * in the middle of a small one with nothing bigger near. A later set is merged into an existing map; low-angle views
 * never replace good ones ({@code <Genus>.raw.png} keeps the angles).
 */
final class GenusMapBuilder {

    static final double STEP = 0.05;
    static final int ROWS = 3600;
    static final int COLS = 7200;
    private static final double INSIDE_KM = 1.5;
    /** Low-angle ground is placed less exactly. */
    private static final double INSIDE_LOW_KM = 2.0;

    /** How one shot went; {@code map} is null when it could not be placed. */
    record Placed(Path base, ScannerShot shot, byte[] map, String how) {
        boolean ok() {
            return map != null;
        }
    }

    private GenusMapBuilder() {
    }

    /** Builds or updates the maps for one set and returns the shots; throws when none could be placed. */
    static List<Placed> build(Path shotsDir, String set, Path mapsDir) throws IOException, InterruptedException {
        List<Path> bases;
        try (Stream<Path> files = Files.list(shotsDir)) {
            bases = files.map(p -> p.getFileName().toString())
                    .filter(n -> n.startsWith(set + "_") && n.endsWith(".png"))
                    .sorted().map(n -> shotsDir.resolve(n.substring(0, n.length() - 4))).toList();
        }
        if (bases.isEmpty()) {
            throw new IOException("No shots for " + set);
        }
        List<Placed> done = place(bases);
        List<Placed> good = done.stream().filter(Placed::ok).toList();
        if (good.isEmpty()) {
            throw new IOException("None of the shots could be placed: " + done.get(0).how());
        }
        write(good, set, mapsDir);
        return done;
    }

    static List<Placed> place(List<Path> bases) throws IOException, InterruptedException {
        // Two at a time, at low priority: the game is running.
        ExecutorService pool = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "genus-map-builder");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });
        try {
            List<Callable<Placed>> jobs = new ArrayList<>();
            for (Path base : bases) {
                jobs.add(() -> placeAlone(base));
            }
            List<Placed> done = results(pool.invokeAll(jobs));
            Placed best = done.stream().filter(Placed::ok).min(Comparator.comparingDouble(p -> p.shot().errorKm))
                    .orElse(null);
            if (best == null) {
                return done;
            }
            jobs.clear();
            for (Placed p : done) {
                jobs.add(() -> p.ok() || p.shot() == null || !p.shot().hasEdge() ? p : placeLike(p.base(), best));
            }
            return results(pool.invokeAll(jobs));
        } finally {
            pool.shutdown();
        }
    }

    private static List<Placed> results(List<Future<Placed>> from) throws IOException, InterruptedException {
        List<Placed> out = new ArrayList<>();
        for (Future<Placed> f : from) {
            try {
                out.add(f.get());
            } catch (ExecutionException e) {
                throw new IOException(e.getCause());
            }
        }
        return out;
    }

    private static Placed placeAlone(Path base) throws IOException {
        ScannerShot shot = null;
        try {
            shot = new ScannerShot(base);
            shot.place();
            return new Placed(base, shot, shot.toMap(STEP), String.format(Locale.ROOT,
                    "accurate to about %.1f km (%d grid tiles, edge %+.1f km)", shot.errorKm, shot.tiles, shot.edgeKm));
        } catch (ScannerShot.PlacementException e) {
            return new Placed(base, shot, null, e.getMessage());
        }
    }

    private static Placed placeLike(Path base, Placed best) throws IOException {
        ScannerShot shot = null;
        try {
            shot = new ScannerShot(base);
            shot.placeLike(best.shot().correction(), best.shot());
            return new Placed(base, shot, shot.toMap(STEP), String.format(Locale.ROOT,
                    "lined up with the %s shot, %s, edge %+.1f km", best.shot().genus,
                    shot.matched > .5 ? String.format(Locale.ROOT, "match %.2f", shot.matched)
                            : shot.usedLines ? "by its own grid lines" : "by heading only", shot.edgeKm));
        } catch (ScannerShot.PlacementException e) {
            return new Placed(base, shot, null, e.getMessage());
        }
    }

    private static void write(List<Placed> good, String set, Path mapsDir) throws IOException {
        ScannerShot first = good.get(0).shot();
        Path folder = mapsDir.resolve(GenusPatchStore.fileName(first.body));
        Files.createDirectories(folder);
        Path index = folder.resolve("map.json");
        JsonObject info;
        if (Files.exists(index)) {
            info = JsonParser.parseString(Files.readString(index, StandardCharsets.UTF_8)).getAsJsonObject();
        } else {
            info = new JsonObject();
            info.addProperty("version", 1);
            info.addProperty("body", first.body);
            info.addProperty("radius", first.radius);
            info.addProperty("step", STEP);
            info.add("genuses", new JsonObject());
        }
        for (Placed p : good) {
            String name = GenusPatchStore.fileName(p.shot().genus);
            Path raw = folder.resolve(name + ".raw.png");
            byte[] cells = p.map();
            if (Files.exists(raw)) {
                merge(cells, readCells(raw));
            }
            writeCells(raw, cells);
            writeCells(folder.resolve(name + ".png"), shown(cells, p.shot().radius));
            JsonObject g = new JsonObject();
            g.addProperty("file", name + ".png");
            if (Double.isNaN(p.shot().errorKm)) {
                g.add("accuracyKm", JsonNull.INSTANCE);
            } else {
                g.addProperty("accuracyKm", Math.round(p.shot().errorKm * 100) / 100.0);
            }
            g.addProperty("set", set);
            info.getAsJsonObject("genuses").add(p.shot().genus, g);
        }
        JsonArray all = new JsonArray();
        first.genusesOnBody.forEach(all::add);
        info.add("genusesOnBody", all);
        info.addProperty("updated", LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS).toString());
        byte[] text = new GsonBuilder().setPrettyPrinting().serializeNulls().disableHtmlEscaping().create().toJson(info)
                .getBytes(StandardCharsets.UTF_8);
        replace(index, out -> out.write(text));
    }

    /** Puts what the older map knows better into the new one. */
    static void merge(byte[] cells, byte[] old) {
        for (int i = 0; i < cells.length; i++) {
            if (cells[i] < 3 && (cells[i] == 0 || old[i] >= 3)) {
                cells[i] = old[i];
            }
        }
    }

    static byte[] shown(byte[] all, double radiusM) {
        double km = radiusM * Math.PI / 180 / 1000 * STEP;
        int alone = (int) (8 / km);
        // Only the rows that were seen, with room around them for the averages below.
        int top = 0;
        while (top < ROWS && emptyRow(all, top)) {
            top++;
        }
        if (top == ROWS) {
            return new byte[all.length];
        }
        int bottom = ROWS - 1;
        while (emptyRow(all, bottom)) {
            bottom--;
        }
        top = Math.max(0, top - alone - 8);
        bottom = Math.min(ROWS - 1, bottom + alone + 8);
        int rows = bottom - top + 1;
        int from = top * COLS;
        int n = rows * COLS;
        float[] yes = new float[n];
        for (int i = 0; i < n; i++) {
            yes[i] = all[from + i] == 2 || all[from + i] == 4 ? 1 : 0;
        }
        // Some genuses are drawn as speckles; look past them.
        float[] smooth = ScannerShot.box(yes, COLS, rows, 2);
        boolean[] solid = new boolean[n];
        for (int i = 0; i < n; i++) {
            solid[i] = smooth[i] > .5f;
        }
        boolean[] inside = wellInside(solid, rows, top, km, INSIDE_KM);
        boolean[] insideLow = wellInside(solid, rows, top, km, INSIDE_LOW_KM);
        byte[] out = new byte[all.length];
        float[] deep = new float[n];
        for (int i = 0; i < n; i++) {
            byte c = all[from + i];
            boolean y = yes[i] > 0;
            boolean d = y && (insideLow[i] || inside[i] && c == 4);
            deep[i] = d ? 1 : 0;
            out[from + i] = (byte) (c == 0 ? 0 : d ? 3 : y ? 2 : 1);
        }
        // A patch too small for that still counts, by its middle, when there is nothing bigger close by.
        float[] bigNear = ScannerShot.box(deep, COLS, rows, alone);
        float[] share = ScannerShot.box(yes, COLS, rows, Math.max(1, (int) Math.rint(1.2 / km)));
        for (int i = 0; i < n; i++) {
            if (yes[i] > 0 && bigNear[i] < 1e-7f && share[i] > .6f) {
                out[from + i] = 3;
            }
        }
        return out;
    }

    private static boolean emptyRow(byte[] all, int row) {
        for (int i = row * COLS; i < (row + 1) * COLS; i++) {
            if (all[i] != 0) {
                return false;
            }
        }
        return true;
    }

    /** True where everything within {@code insideKm} is also yes. Wraps around in longitude. */
    private static boolean[] wellInside(boolean[] yes, int rows, int top, double km, double insideKm) {
        int n = (int) Math.ceil(insideKm / km);
        boolean[] out = new boolean[yes.length];
        int[] gap = new int[COLS]; // the last row above or at the window's end that is not yes
        int[] since = new int[COLS + 1];
        java.util.Arrays.fill(gap, -1);
        for (int r = -n; r < rows; r++) {
            int in = r + n;
            for (int c = 0; c < COLS; c++) {
                if (in >= rows || !yes[in * COLS + c]) {
                    gap[c] = in;
                }
            }
            if (r < 0) {
                continue;
            }
            for (int c = 0; c < COLS; c++) {
                since[c + 1] = since[c] + (gap[c] >= r - n ? 1 : 0);
            }
            double cos = Math.max(Math.cos(Math.toRadians(90 - (top + r + .5) * STEP)), .02);
            int w = Math.min(COLS / 2 - 1, (int) Math.ceil(insideKm / (km * cos)));
            for (int c = 0; c < COLS; c++) {
                if (yes[r * COLS + c]) {
                    int a = c - w;
                    int b = c + w + 1;
                    int no = since[Math.min(b, COLS)] - since[Math.max(a, 0)];
                    if (a < 0) {
                        no += since[COLS] - since[COLS + a];
                    }
                    if (b > COLS) {
                        no += since[b - COLS];
                    }
                    out[r * COLS + c] = no == 0;
                }
            }
        }
        return out;
    }

    static byte[] readCells(Path png) throws IOException {
        BufferedImage image;
        try (var in = Files.newInputStream(png)) {
            image = ImageIO.read(in);
        }
        if (image == null || image.getWidth() != COLS || image.getHeight() != ROWS
                || !(image.getRaster().getDataBuffer() instanceof DataBufferByte data) || data.getSize() != ROWS * COLS) {
            throw new IOException("Not a genus map: " + png);
        }
        return data.getData();
    }

    private static void writeCells(Path png, byte[] cells) throws IOException {
        BufferedImage image = new BufferedImage(COLS, ROWS, BufferedImage.TYPE_BYTE_GRAY);
        System.arraycopy(cells, 0, ((DataBufferByte) image.getRaster().getDataBuffer()).getData(), 0, cells.length);
        replace(png, out -> ImageIO.write(image, "png", out));
    }

    private interface Writer {
        void to(OutputStream out) throws IOException;
    }

    /** Writes beside the target, then swaps it in, so the ExoBio tab never reads half a file. */
    private static void replace(Path target, Writer writer) throws IOException {
        Path part = target.resolveSibling(target.getFileName() + ".tmp");
        try (OutputStream out = Files.newOutputStream(part)) {
            writer.to(out);
        }
        Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
    }
}
