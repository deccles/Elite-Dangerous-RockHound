package org.dce.ed;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.geom.AffineTransform;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.swing.SwingUtilities;

import org.dce.ed.exobiology.GenusPatchMap;
import org.dce.ed.exobiology.GenusPatchStore;
import org.dce.ed.ui.EdoUi;

/**
 * The genus patches on the biology map: a genus selector, a tint where the chosen genus grows, and the way to the
 * closest patch. Shown only on planets whose scanner colours were captured. All methods run on the EDT; files are
 * read and the closest patch is searched on a background thread.
 */
final class BioPatchLayer {

    private static final int TINT = new Color(60, 150, 255, 85).getRGB();
    private static final Color CHIP_ON = new Color(40, 110, 200, 215);
    private static final Color CHIP_HOVER = new Color(70, 70, 90, 200);
    private static final Color POINTER = new Color(110, 190, 255);
    private static final Color DONE = new Color(0x40, 0xE0, 0x70);
    private static final int CELL = 3;
    private static final int PAD = 8;
    private static final int CHECK_MS = 2000;
    /** Search again after moving this far; the distance shown is always for the current position. */
    private static final double SEARCH_MOVE_M = 150.0;

    /** How far along a genus is in the species table. */
    enum Progress { NONE, STARTED, DONE }

    /** What the map shows right now: screen centre of the commander, scale, position and which way is up. */
    record View(int width, int height, int cx, int cy, double pxPerM, double lat, double lon, double upDeg,
            double radiusM) {

        double[] toPixel(double toLat, double toLon) {
            double d = distanceM(toLat, toLon) * pxPerM;
            double a = Math.toRadians(bearing(toLat, toLon) - upDeg);
            return new double[] { cx + Math.sin(a) * d, cy - Math.cos(a) * d };
        }

        double distanceM(double toLat, double toLon) {
            double p1 = Math.toRadians(lat);
            double p2 = Math.toRadians(toLat);
            double s = Math.sin((p2 - p1) / 2);
            double t = Math.sin(Math.toRadians(toLon - lon) / 2);
            return 2 * radiusM * Math.asin(Math.min(1, Math.sqrt(s * s + Math.cos(p1) * Math.cos(p2) * t * t)));
        }

        double bearing(double toLat, double toLon) {
            double p1 = Math.toRadians(lat);
            double p2 = Math.toRadians(toLat);
            double dl = Math.toRadians(toLon - lon);
            double b = Math.toDegrees(Math.atan2(Math.sin(dl) * Math.cos(p2),
                    Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl)));
            return (b + 360.0) % 360.0;
        }
    }

    private final Runnable repaint;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "bio-patch-maps");
        t.setDaemon(true);
        return t;
    });

    private String body;
    private GenusPatchStore.Entry entry;
    private long lastCheckMs;
    private boolean checking;
    private Map<String, Progress> progress = new LinkedHashMap<>();

    /** The genus the commander picked; null follows the species table. */
    private String picked;
    /** The scanner selection that was followed last. */
    private GenusPatchStore.ScannerGenus scanner;

    private String mapGenus;
    private long mapStamp;
    private GenusPatchMap map;
    private boolean loading;

    private GenusPatchMap.Target target;
    private GenusPatchMap searchedMap;
    private double searchedLat;
    private double searchedLon;
    private boolean searching;

    private final Map<String, Rectangle> chips = new LinkedHashMap<>();
    private String hovered;
    private BufferedImage tint;
    private View tintView;
    private GenusPatchMap tintMap;
    private double tintE;
    private double tintS;

    BioPatchLayer(Runnable repaint) {
        this.repaint = repaint;
    }

    /** Called with each paint: which planet this is and how far each species is. */
    void update(String bodyName, Map<String, Progress> speciesProgress) {
        if (bodyName == null || !bodyName.equals(body)) {
            body = bodyName;
            entry = null;
            picked = null;
            scanner = null;
            map = null;
            mapGenus = null;
            target = null;
            searchedMap = null;
            chips.clear();
            lastCheckMs = 0;
        }
        checkFiles();
        if (entry == null) {
            chips.clear();
            return;
        }
        Map<String, Progress> next = new LinkedHashMap<>();
        for (String genus : entry.files().keySet()) {
            Progress p = Progress.NONE;
            for (Map.Entry<String, Progress> s : speciesProgress.entrySet()) {
                if (names(s.getKey(), genus) && s.getValue().compareTo(p) > 0) {
                    p = s.getValue();
                }
            }
            next.put(genus, p);
        }
        // Finishing the picked genus hands the choice back, which moves on to the next one.
        if (picked != null && next.get(picked) == Progress.DONE && progress.get(picked) != Progress.DONE
                && progress.containsKey(picked)) {
            picked = null;
        }
        if (picked != null && !next.containsKey(picked)) {
            picked = null;
        }
        followScanner(next);
        progress = next;
        loadMap();
    }

    /** Opens on the genus last selected in the surface scanner. A finished one only when it was just selected there. */
    private void followScanner(Map<String, Progress> next) {
        GenusPatchStore.ScannerGenus now = entry.scanner();
        if (now == null || now.equals(scanner)) {
            return;
        }
        boolean justSelected = scanner != null && now.chosen();
        scanner = now;
        if (next.containsKey(now.genus()) && (justSelected || next.get(now.genus()) != Progress.DONE)) {
            picked = now.genus();
        }
    }

    private static boolean names(String species, String genus) {
        return species.toLowerCase(Locale.ROOT).contains(genus.toLowerCase(Locale.ROOT));
    }

    /** The genus shown: the picked one, else the one being sampled, else the first unfinished one, else the last one
     * shown: there is always one on a planet with maps. */
    String selected() {
        if (entry == null) {
            return null;
        }
        if (picked != null) {
            return picked;
        }
        String first = null;
        for (Map.Entry<String, Progress> e : progress.entrySet()) {
            if (e.getValue() == Progress.STARTED) {
                return e.getKey();
            }
            if (e.getValue() == Progress.NONE && first == null) {
                first = e.getKey();
            }
        }
        if (first == null && !progress.isEmpty()) {
            return progress.containsKey(mapGenus) ? mapGenus : progress.keySet().iterator().next();
        }
        return first;
    }

    private void checkFiles() {
        long now = System.currentTimeMillis();
        if (checking || body == null || now - lastCheckMs < CHECK_MS) {
            return;
        }
        lastCheckMs = now;
        checking = true;
        String forBody = body;
        GenusPatchStore.Entry known = entry;
        worker.execute(() -> {
            GenusPatchStore.Entry found = GenusPatchStore.find(forBody, known);
            SwingUtilities.invokeLater(() -> {
                checking = false;
                if (forBody.equals(body) && found != entry) {
                    entry = found;
                    repaint.run();
                }
            });
        });
    }

    private void loadMap() {
        String genus = selected();
        if (genus == null || loading || (genus.equals(mapGenus) && mapStamp == entry.stamp())) {
            return;
        }
        if (!genus.equals(mapGenus)) {
            map = null;
            target = null;
        }
        loading = true;
        GenusPatchStore.Entry from = entry;
        worker.execute(() -> {
            GenusPatchMap read = null;
            try {
                read = GenusPatchMap.read(from.files().get(genus), from.radiusM());
            } catch (Exception ex) {
                System.err.println("BioPatchLayer: could not read the " + genus + " map: " + ex);
            }
            GenusPatchMap loaded = read;
            SwingUtilities.invokeLater(() -> {
                loading = false;
                if (from.body().equals(body) && genus.equals(selected())) {
                    map = loaded;
                    mapGenus = genus;
                    mapStamp = from.stamp();
                }
                repaint.run();
            });
        });
    }

    private void search(View v) {
        if (map == null || searching) {
            return;
        }
        boolean moved = searchedMap != map || v.distanceM(searchedLat, searchedLon) > SEARCH_MOVE_M;
        if (!moved) {
            return;
        }
        searching = true;
        GenusPatchMap in = map;
        worker.execute(() -> {
            GenusPatchMap.Target found = in.nearest(v.lat(), v.lon());
            SwingUtilities.invokeLater(() -> {
                searching = false;
                if (in == map) {
                    target = found;
                    searchedMap = in;
                    searchedLat = v.lat();
                    searchedLon = v.lon();
                }
                repaint.run();
            });
        });
    }

    // ---- drawing ---------------------------------------------------------------------------------------

    /** Under the grid: where the chosen genus grows. */
    void paintPatches(Graphics2D g2, View v) {
        if (selected() == null || map == null) {
            return;
        }
        search(v);
        // The tint is drawn once, north up and larger than the map, then only moved and turned while it still
        // covers the map, so that a gliding map costs little.
        double up = Math.toRadians(v.upDeg());
        double mx = v.width() / 2.0 - v.cx();
        double my = v.height() / 2.0 - v.cy();
        double middleE = mx * Math.cos(up) - my * Math.sin(up);
        double middleS = mx * Math.sin(up) + my * Math.cos(up);
        double need = Math.hypot(v.width(), v.height()) / 2.0;
        double[] from = tintView == null ? null : new View(0, 0, 0, 0, v.pxPerM(), v.lat(), v.lon(), 0, v.radiusM())
                .toPixel(tintView.lat(), tintView.lon());
        if (tint == null || tintMap != map || v.pxPerM() != tintView.pxPerM() || v.radiusM() != tintView.radiusM()
                || Math.max(Math.abs(middleE - from[0] - tintE), Math.abs(middleS - from[1] - tintS)) + need
                > tint.getWidth() * CELL / 2.0) {
            tintE = middleE;
            tintS = middleS;
            tint = render(v, (int) Math.ceil(need * 2.5 / CELL));
            tintView = v;
            tintMap = map;
        }
        double[] at = v.toPixel(tintView.lat(), tintView.lon());
        AffineTransform saved = g2.getTransform();
        g2.translate(at[0], at[1]);
        g2.rotate(-up);
        double half = tint.getWidth() * CELL / 2.0;
        g2.drawImage(tint, new AffineTransform(CELL, 0, 0, CELL, tintE - half, tintS - half), null);
        g2.setTransform(saved);
    }

    /** North up, centred on (tintE, tintS): pixels east and south of the commander. */
    private BufferedImage render(View v, int size) {
        BufferedImage out = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        double p1 = Math.toRadians(v.lat());
        double sin1 = Math.sin(p1);
        double cos1 = Math.cos(p1);
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                double dx = tintE + (x + 0.5 - size / 2.0) * CELL;
                double dy = -(tintS + (y + 0.5 - size / 2.0) * CELL);
                double d = Math.hypot(dx, dy) / v.pxPerM() / v.radiusM();
                if (d > Math.PI) {
                    continue;
                }
                double b = Math.atan2(dx, dy);
                double sin2 = sin1 * Math.cos(d) + cos1 * Math.sin(d) * Math.cos(b);
                double lon = v.lon() + Math.toDegrees(Math.atan2(Math.sin(b) * Math.sin(d) * cos1,
                        Math.cos(d) - sin1 * sin2));
                if (map.at(Math.toDegrees(Math.asin(Math.max(-1, Math.min(1, sin2)))), lon) >= GenusPatchMap.PRESENT) {
                    out.setRGB(x, y, TINT);
                }
            }
        }
        return out;
    }

    /** Over everything else: the selector and the pointer to the closest patch. */
    void paintControls(Graphics2D g2, View v) {
        chips.clear();
        if (entry == null) {
            return;
        }
        Font font = g2.getFont();
        g2.setFont(font.deriveFont(Font.PLAIN, 12f));
        FontMetrics fm = g2.getFontMetrics();
        int h = fm.getHeight() + 6;
        int y = PAD;
        String on = selected();
        for (Map.Entry<String, Progress> e : progress.entrySet()) {
            boolean done = e.getValue() == Progress.DONE;
            Rectangle r = new Rectangle(PAD, y, fm.stringWidth(e.getKey()) + 16 + (done ? 14 : 0), h);
            chips.put(e.getKey(), r);
            boolean chosen = e.getKey().equals(on);
            g2.setColor(chosen ? CHIP_ON : e.getKey().equals(hovered) ? CHIP_HOVER : EdoUi.Internal.BLACK_ALPHA_140);
            g2.fillRoundRect(r.x, r.y, r.width, r.height, 8, 8);
            g2.setColor(chosen || e.getKey().equals(hovered) ? Color.WHITE : EdoUi.Internal.WHITE_ALPHA_200);
            g2.setStroke(new BasicStroke(1f));
            g2.drawRoundRect(r.x, r.y, r.width - 1, r.height - 1, 8, 8);
            g2.drawString(e.getKey(), r.x + 8, r.y + 3 + fm.getAscent());
            if (done) {
                int tx = r.x + r.width - 18;
                int ty = r.y + r.height / 2;
                g2.setColor(DONE);
                g2.setStroke(new BasicStroke(2f));
                g2.drawPolyline(new int[] { tx, tx + 4, tx + 11 }, new int[] { ty, ty + 4, ty - 5 }, 3);
            }
            y += h + 3;
        }
        if (on != null && map != null && searchedMap == map) {
            paintWay(g2, v, on, fm, y);
        }
        g2.setFont(font);
    }

    private void paintWay(Graphics2D g2, View v, String genus, FontMetrics fm, int y) {
        String line;
        if (map.at(v.lat(), v.lon()) >= GenusPatchMap.PRESENT) {
            line = "You are in a " + genus + " area";
        } else if (target == null) {
            line = "No " + genus + " on the side that was scanned";
        } else {
            double m = v.distanceM(target.lat(), target.lon());
            line = "Nearest " + distance(m) + ", heading " + Math.round(v.bearing(target.lat(), target.lon())) % 360 + "°";
            double[] p = v.toPixel(target.lat(), target.lon());
            if (p[0] >= 0 && p[0] < v.width() && p[1] >= 0 && p[1] < v.height()) {
                paintSpot(g2, p);
            } else {
                paintEdgePointer(g2, v, p, distance(m), fm);
            }
        }
        shadowed(g2, line, PAD, y + fm.getAscent() + 1, Color.WHITE);
    }

    private static void paintSpot(Graphics2D g2, double[] p) {
        for (int i = 0; i < 2; i++) {
            g2.setColor(i == 0 ? new Color(0, 0, 0, 180) : POINTER);
            g2.setStroke(new BasicStroke(i == 0 ? 4f : 2f));
            g2.draw(new Ellipse2D.Double(p[0] - 7, p[1] - 7, 14, 14));
        }
    }

    /** An arrow on the map's edge, on the straight line to the patch, with its distance beside it. */
    private void paintEdgePointer(Graphics2D g2, View v, double[] p, String text, FontMetrics fm) {
        double mx = v.width() / 2.0;
        double my = v.height() / 2.0;
        double dx = p[0] - mx;
        double dy = p[1] - my;
        double side = dx > 0 ? 66 : 16; // clear of the compass and the zoom buttons
        double k = Math.min(Math.max(1, mx - side) / Math.max(1e-9, Math.abs(dx)),
                Math.max(1, my - 16) / Math.max(1e-9, Math.abs(dy)));
        double ax = mx + dx * k;
        double ay = my + dy * k;
        Path2D.Double arrow = new Path2D.Double();
        arrow.moveTo(12, 0);
        arrow.lineTo(-7, -9);
        arrow.lineTo(-3, 0);
        arrow.lineTo(-7, 9);
        arrow.closePath();
        AffineTransform t = AffineTransform.getTranslateInstance(ax, ay);
        t.rotate(Math.atan2(dy, dx));
        java.awt.Shape s = t.createTransformedShape(arrow);
        g2.setColor(new Color(0, 0, 0, 200));
        g2.setStroke(new BasicStroke(3f));
        g2.draw(s);
        g2.setColor(POINTER);
        g2.fill(s);
        // Beside the arrow, towards the middle, so it is never cut off by the edge.
        double len = Math.hypot(dx, dy);
        double tx = ax - dx / len * (18 + fm.stringWidth(text) / 2.0) - fm.stringWidth(text) / 2.0;
        double ty = ay - dy / len * 24 + fm.getAscent() / 2.0 - 1;
        shadowed(g2, text, (int) Math.max(4, Math.min(v.width() - fm.stringWidth(text) - 4, tx)), (int) ty, POINTER);
    }

    private static void shadowed(Graphics2D g2, String s, int x, int y, Color color) {
        g2.setColor(new Color(0, 0, 0, 220));
        g2.drawString(s, x + 1, y + 1);
        g2.drawString(s, x - 1, y + 1);
        g2.setColor(color);
        g2.drawString(s, x, y);
    }

    static String distance(double m) {
        if (m < 1000) {
            return String.format(Locale.ROOT, "%.0f m", m);
        }
        return String.format(Locale.ROOT, m < 10_000 ? "%.1f km" : "%.0f km", m / 1000);
    }

    // ---- selector --------------------------------------------------------------------------------------

    String chipAt(Point p) {
        for (Map.Entry<String, Rectangle> e : chips.entrySet()) {
            if (e.getValue().contains(p)) {
                return e.getKey();
            }
        }
        return null;
    }

    /** Show a genus. Choosing the one already shown changes nothing: one click can arrive as a click and a rest. */
    void choose(String genus) {
        picked = genus;
        repaint.run();
    }

    void setHovered(String genus) {
        if (genus == null ? hovered != null : !genus.equals(hovered)) {
            hovered = genus;
            repaint.run();
        }
    }

    List<String> chipNames() {
        return new ArrayList<>(chips.keySet());
    }

    Rectangle chipBounds(String genus) {
        return chips.get(genus);
    }

    GenusPatchMap.Target target() {
        return target;
    }

    boolean ready() {
        return map != null && searchedMap == map && !searching && !loading;
    }
}
