package org.dce.ed.exobiology.scan;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import javax.imageio.ImageIO;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.SourceDataLine;

import org.dce.ed.OverlayPreferences;
import org.dce.ed.binds.EliteControls;
import org.dce.ed.exec.JarExecRunner;
import org.dce.ed.exobiology.GenusPatchStore;
import org.dce.ed.ui.GameBanner;
import org.dce.ed.util.EliteControlSender;
import org.dce.ed.util.WindowsNativeMousePassThrough;
import org.dce.ed.util.EliteWindowFocus;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.jna.platform.win32.WinDef.HWND;

/**
 * Captures the surface scanner's colours for every genus on a planet and turns them into the maps of the ExoBio tab.
 * It starts by itself when the ship arrives at a mapped planet, or on the scan key: it opens the scanner, reads the name under
 * "Signals filter", takes a picture, presses Elite's own "next genus" key, and repeats until it has them all.
 * When it is done it closes the scanner. Closing it earlier or leaving the game's window stops the scan.
 *
 * <p>While the commander uses the scanner, it also remembers which genus is selected, for the ExoBio tab.
 *
 * <p>All of it runs on one background thread; the maps are made on another.
 */
public final class GenusScanService {

    public static final String STARTING_SPEECH = "Surface scan starting. Let go of the controls.";
    public static final String DONE_SPEECH = "Surface scan complete.";
    public static final String STOPPED_SPEECH = "Surface scan stopped.";

    /** How the scan reports: something to say (or null) and a line for the overlay. */
    public interface Announcer {
        void announce(String speech, String status, boolean error);
    }

    /** Why the scan did not start, or stopped. */
    private static final class Stopped extends Exception {
        private static final long serialVersionUID = 1L;

        Stopped(String message) {
            super(message);
        }
    }

    private static final class Shot {
        BufferedImage image;
        StatusFile.Reading status;
        StatusFile.Reading next;
        Instant start;
        Instant end;
    }

    /** Wait after each genus change, for the colours to be redrawn. */
    private static final int SETTLE_MS = 1200;
    /** Time to read the warning and let go of the controls. */
    private static final int WARNING_MS = 1400;
    private static final int KEEP_SETS = 10;
    private static final int SCANNER_LOOK_MS = 1000;
    private static final DateTimeFormatter SET = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss-SSS")
            .withZone(ZoneId.systemDefault());
    private static final Pattern SET_NAME = Pattern.compile("(\\d{4}-\\d\\d-\\d\\d_\\d\\d-\\d\\d-\\d\\d-\\d{3})_.*");
    private static final Pattern FOV = Pattern.compile("<FOV>([\\d.]+)</FOV>");

    private static volatile GenusScanService running;

    private final StatusFile status;
    private final GenusList genuses;
    private final ArrivalWatch arrival;
    private final Path shotsDir;
    private final Announcer announcer;
    private final ExecutorService maps = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "genus-maps");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    private volatile boolean scanNow;
    private WindowsTextReader reader;
    private String told;
    private long lastLook;
    private String lastChoice;

    private GenusScanService(Path journalDir, Path shotsDir, Announcer announcer) {
        this.status = new StatusFile(journalDir.resolve("Status.json"));
        this.genuses = new GenusList(journalDir);
        this.arrival = new ArrivalWatch(body -> genuses.of(body) != null);
        this.shotsDir = shotsDir;
        this.announcer = announcer;
    }

    /** Starts watching; does nothing outside Windows or without a journal folder. */
    public static synchronized void start(Path journalDir, Announcer announcer) {
        if (running != null || journalDir == null || GenusPatchStore.directory() == null || !WindowsNativeMousePassThrough.isWindows()) {
            return;
        }
        Path shots = Path.of(System.getProperty("user.home", "."), ".edo", "heatmap-shots");
        running = new GenusScanService(journalDir, shots, announcer);
        Thread t = new Thread(running::run, "genus-scan");
        t.setDaemon(true);
        t.start();
    }

    /** The scan key was pressed. */
    public static void requestScan() {
        GenusScanService s = running;
        if (s != null && OverlayPreferences.isGenusScanEnabled() && EliteWindowFocus.isEliteForeground()) {
            s.scanNow = true;
        }
    }

    private void run() {
        Instant last = Instant.MIN;
        while (true) {
            try {
                Thread.sleep(50);
                if (!OverlayPreferences.isGenusScanEnabled()) {
                    scanNow = false;
                    continue;
                }
                boolean asked = scanNow;
                scanNow = false;
                boolean auto = false;
                Instant written = status.written();
                if (!written.equals(last)) {
                    last = written;
                    StatusFile.Reading now = status.read();
                    // A running script has the controls; look again when it is finished.
                    auto = JarExecRunner.runningProcessCount() == 0
                            && arrival.arrived(now, OverlayPreferences.getGenusScanFireGroup());
                    tellWaiting(now);
                }
                if (asked || auto) {
                    scan(auto);
                    scanNow = false; // presses made while it was working
                } else {
                    watchChoice();
                }
            } catch (InterruptedException e) {
                return;
            } catch (IOException e) {
                pause(); // Elite is closed or busy
            } catch (Exception | LinkageError e) {
                System.err.println("GenusScanService: " + e);
                pause();
            }
        }
    }

    private static void pause() {
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void tellWaiting(StatusFile.Reading now) {
        String w = arrival.waiting();
        if (w != null && !w.equals(told)) {
            announcer.announce(null, "Genus scan waits: " + w, false);
        }
        told = w;
    }

    private void scan(boolean auto) throws InterruptedException {
        try {
            Controls controls = controls(); // before asking anyone to let go of theirs
            if (auto) {
                GameBanner.show("SURFACE SCAN STARTING",
                        "Let go of the controls - genus maps of " + status.read().bodyName());
                announcer.announce(STARTING_SPEECH, "Surface scan starting", false);
                tones(520, 660, 780);
                Thread.sleep(WARNING_MS);
            }
            int saved = cycle(controls);
            arrival.done();
            boolean closed = closeScanner(controls.exit());
            announcer.announce(DONE_SPEECH, "Scanned " + saved + " genus maps"
                    + (closed ? "" : "; close the scanner yourself"), false);
            tones(1200);
        } catch (Stopped | IOException | RuntimeException | LinkageError e) {
            System.err.println("GenusScanService: scan stopped: " + e);
            announcer.announce(STOPPED_SPEECH, "Surface scan stopped: " + e.getMessage(), true);
            tones(300, 300);
        } finally {
            GameBanner.hide();
        }
    }

    /** The planet the scanner shows. Far out, Status.json names no body; then it is the targeted one. */
    private GenusList.Planet planet(StatusFile.Reading s) {
        return genuses.of(s.bodyName() != null ? s.bodyName() : s.destination());
    }

    private int cycle(Controls controls) throws Stopped, IOException, InterruptedException {
        HWND window = EliteWindowFocus.findEliteWindow();
        if (window == null) {
            throw new Stopped("Elite is not running");
        }
        GenusList.Planet planet = planet(status.read());
        if (planet == null) {
            throw new Stopped("no genus list for this planet; map it with probes first");
        }
        double fov = fov();
        openReader();
        openScanner(controls.fire());
        List<String> want = planet.genuses();
        Map<String, Shot> shots = new LinkedHashMap<>();
        List<String> seen = new ArrayList<>();
        String current = null;
        String problem = null;
        // A press does not always move exactly one filter on, so allow several times round (plus All and mining).
        int limit = 4 * (want.size() + 2);
        try {
            for (int i = 1; shots.size() < want.size(); i++) {
                GameBanner.show("SCANNING GENUS MAPS",
                        "Hands off the controls - " + shots.size() + " of " + want.size() + " done");
                if (i > limit) {
                    throw new Stopped("gave up after " + limit + " tries");
                }
                Shot shot = new Shot();
                shot.status = status.read();
                shot.start = Instant.now();
                shot.image = EliteWindowShot.take(window);
                shot.end = Instant.now();
                stillScanning();
                String text = reader.read(FilterName.picture(shot.image));
                current = FilterName.match(text, want);
                seen.add(current == null ? text : current);
                if (current != null) {
                    shots.putIfAbsent(current, shot);
                }
                if (shots.size() < want.size()) {
                    EliteControlSender.tap(controls.next());
                    long until = System.nanoTime() + SETTLE_MS * 1_000_000L;
                    addNextStatus(shot, until);
                    Thread.sleep(Math.max(0, (until - System.nanoTime()) / 1_000_000));
                } else {
                    addNextStatus(shot, System.nanoTime() + 3_000_000_000L);
                }
            }
        } catch (Stopped | IOException | IllegalStateException e) {
            problem = e.getMessage();
        }
        System.out.println("GenusScanService: " + planet.body() + ", filters seen: " + seen);
        if (!shots.isEmpty()) {
            maps.execute(() -> saveAndBuild(planet, shots, fov));
        }
        if (current != null) {
            GenusPatchStore.rememberScannerGenus(planet.body(), current, false);
            lastChoice = planet.body() + "/" + current;
        }
        if (problem != null) {
            throw new Stopped(problem + " (" + shots.size() + " of " + want.size() + " done)");
        }
        return shots.size();
    }

    private void stillScanning() throws Stopped, IOException, InterruptedException {
        if (!EliteWindowFocus.isEliteForeground()) {
            throw new Stopped("Elite is no longer the active window");
        }
        if (!status.read().inScanner()) {
            throw new Stopped("the surface scanner was closed");
        }
    }

    private void openScanner(EliteControls.Control fire) throws Stopped, IOException, InterruptedException {
        StatusFile.Reading s = status.read();
        if (!EliteWindowFocus.isEliteForeground()) {
            throw new Stopped("Elite is not the active window");
        }
        if (s.inScanner()) {
            return;
        }
        char group = OverlayPreferences.getGenusScanFireGroup();
        if (!s.flag(StatusFile.SUPERCRUISE)) {
            throw new Stopped("the scanner only opens in supercruise");
        }
        if (!s.flag(StatusFile.ANALYSIS_MODE)) {
            throw new Stopped("switch the HUD to analysis mode first");
        }
        if (s.guiFocus() != 0) {
            throw new Stopped("close the open panel or map first");
        }
        if (s.fireGroup() != group) {
            throw new Stopped("fire group " + s.fireGroup() + " is selected, the scanner is on " + group);
        }
        // Pressed only once: with the scanner already open, firing launches a probe.
        EliteControlSender.tap(fire);
        long until = System.nanoTime() + 5_000_000_000L;
        while (!status.read().inScanner()) {
            if (System.nanoTime() > until) {
                throw new Stopped("the scanner did not open");
            }
            Thread.sleep(50);
        }
        Thread.sleep(1500); // the view fades in
    }

    /** Back to flying. Only while the scanner is open and the game has the keyboard, so the key can do nothing else. */
    private boolean closeScanner(EliteControls.Control exit) throws IOException, InterruptedException {
        if (!status.read().inScanner()) {
            return true;
        }
        if (exit == null || !EliteWindowFocus.isEliteForeground()) {
            return false;
        }
        EliteControlSender.tap(exit);
        long until = System.nanoTime() + 3_000_000_000L;
        while (status.read().inScanner()) {
            if (System.nanoTime() > until) {
                return false;
            }
            Thread.sleep(50);
        }
        return true;
    }

    /** The ship controls the scan can use, by their names in Elite's bindings. */
    public static final List<String> CONTROLS = List.of("PrimaryFire", "SecondaryFire", "ExplorationSAANextGenus",
            "ExplorationSAAPreviousGenus", "ExplorationSAAExitThirdPerson");

    /** The control the scan cannot do without and that has no key or mouse button in {@code ship}, or null. */
    public static String missingControl(Map<String, EliteControls.Control> ship, boolean secondaryFire) {
        return Controls.of(ship, secondaryFire).missing(secondaryFire);
    }

    /** What the scan presses; {@code exit} is null when the commander must close the scanner. */
    private record Controls(EliteControls.Control fire, EliteControls.Control next, EliteControls.Control exit) {

        static Controls find(boolean secondaryFire) {
            return of(EliteControls.findAll(CONTROLS), secondaryFire);
        }

        static Controls of(Map<String, EliteControls.Control> ship, boolean secondaryFire) {
            // Stepping backwards through the filters finds them all as well.
            EliteControls.Control next = ship.get("ExplorationSAANextGenus");
            return new Controls(ship.get(secondaryFire ? "SecondaryFire" : "PrimaryFire"),
                    next != null ? next : ship.get("ExplorationSAAPreviousGenus"),
                    ship.get("ExplorationSAAExitThirdPerson"));
        }

        String missing(boolean secondaryFire) {
            return fire == null ? (secondaryFire ? "secondary fire" : "primary fire") : next == null ? "next genus" : null;
        }
    }

    /** For the preferences: which keys the scan will press, and what still needs one. */
    public static String describeControls(boolean secondaryFire) {
        Controls c = Controls.find(secondaryFire);
        String keys = "Elite's keys: fire " + label(c.fire()) + ", next genus " + label(c.next()) + ", close scanner "
                + label(c.exit()) + ".";
        String missing = c.missing(secondaryFire);
        if (missing != null) {
            return keys + "\nThe scan cannot run: give " + missing + " a keyboard key or mouse button in Elite's controls.";
        }
        return c.exit() != null ? keys
                : keys + "\nTo have the scanner closed for you, give it a keyboard key in Elite's controls.";
    }

    private static String label(EliteControls.Control c) {
        return c == null ? "(none)" : c.label();
    }

    private static Controls controls() throws Stopped {
        boolean secondary = OverlayPreferences.isGenusScanSecondaryFire();
        Controls c = Controls.find(secondary);
        String missing = c.missing(secondary);
        if (missing != null) {
            throw new Stopped("Elite has no keyboard key or mouse button for " + missing);
        }
        return c;
    }

    /** Waits for the first Status.json written after the picture. */
    private void addNextStatus(Shot shot, long until) throws IOException, InterruptedException {
        while (shot.next == null && System.nanoTime() < until) {
            if (status.written().isAfter(shot.end)) {
                shot.next = status.read();
            } else {
                Thread.sleep(20);
            }
        }
    }

    private void openReader() {
        if (reader == null) {
            reader = new WindowsTextReader();
        }
    }

    /** While the scanner is open, remembers the genus the commander selected in it. */
    private void watchChoice() throws IOException, InterruptedException {
        if (System.nanoTime() - lastLook < SCANNER_LOOK_MS * 1_000_000L) {
            return;
        }
        lastLook = System.nanoTime();
        StatusFile.Reading s = status.read();
        HWND window = s.inScanner() ? EliteWindowFocus.findEliteWindow() : null;
        GenusList.Planet planet = window == null ? null : planet(s);
        if (planet == null) {
            return;
        }
        openReader();
        String genus = FilterName.match(reader.read(FilterName.picture(EliteWindowShot.take(window))), planet.genuses());
        if (genus != null && !(planet.body() + "/" + genus).equals(lastChoice)) {
            lastChoice = planet.body() + "/" + genus;
            GenusPatchStore.rememberScannerGenus(planet.body(), genus, true);
        }
    }

    // ---- files, on the map thread --------------------------------------------------------------------------

    private void saveAndBuild(GenusList.Planet planet, Map<String, Shot> shots, double fov) {
        try {
            String set = SET.format(shots.values().iterator().next().start);
            save(shotsDir, set, planet, shots, fov);
            List<GenusMapBuilder.Placed> placed = GenusMapBuilder.build(shotsDir, set, GenusPatchStore.directory());
            List<String> failed = new ArrayList<>();
            for (GenusMapBuilder.Placed p : placed) {
                System.out.println("GenusScanService: " + p.base().getFileName() + ": " + p.how());
                if (!p.ok()) {
                    failed.add(p.shot() == null ? p.base().getFileName().toString() : p.shot().genus);
                }
            }
            announcer.announce(null, failed.isEmpty() ? "Genus maps ready: " + placed.size()
                    : "No map for " + String.join(", ", failed), !failed.isEmpty());
            prune(shotsDir, KEEP_SETS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            System.err.println("GenusScanService: no maps made: " + e);
            announcer.announce(null, "Genus maps not made: " + e.getMessage(), true);
        }
    }

    private static void save(Path dir, String set, GenusList.Planet planet, Map<String, Shot> shots, double fov)
            throws IOException {
        Files.createDirectories(dir);
        JsonArray all = new JsonArray();
        planet.genuses().forEach(all::add);
        for (Map.Entry<String, Shot> e : shots.entrySet()) {
            Shot shot = e.getValue();
            Path base = dir.resolve(set + "_" + e.getKey().replaceAll("[^\\p{L}\\d]", ""));
            try (var out = Files.newOutputStream(ScannerShot.sibling(base, ".png"))) {
                ImageIO.write(shot.image, "png", out);
            }
            shot.image = null;
            Files.writeString(ScannerShot.sibling(base, ".status.json"), shot.status.text(), StandardCharsets.UTF_8);
            JsonObject meta = new JsonObject();
            meta.addProperty("captureStartUtc", shot.start.toString());
            meta.addProperty("captureEndUtc", shot.end.toString());
            meta.addProperty("statusWrittenUtc", shot.status.written().toString());
            if (shot.next != null) {
                Files.writeString(ScannerShot.sibling(base, ".status-next.json"), shot.next.text(),
                        StandardCharsets.UTF_8);
                meta.addProperty("statusNextWrittenUtc", shot.next.written().toString());
            }
            meta.addProperty("fovSetting", fov);
            meta.addProperty("set", set);
            meta.addProperty("body", planet.body());
            meta.addProperty("genus", e.getKey());
            meta.add("genusesOnBody", all);
            Files.writeString(ScannerShot.sibling(base, ".meta.json"),
                    new GsonBuilder().setPrettyPrinting().create().toJson(meta), StandardCharsets.UTF_8);
        }
    }

    /** Deletes the pictures of all but the newest sets; the maps stay. */
    static void prune(Path dir, int keep) throws IOException {
        List<Path> files;
        try (Stream<Path> s = Files.list(dir)) {
            files = s.toList();
        }
        TreeSet<String> sets = new TreeSet<>();
        for (Path f : files) {
            Matcher m = SET_NAME.matcher(f.getFileName().toString());
            if (m.matches()) {
                sets.add(m.group(1));
            }
        }
        while (sets.size() > keep) {
            String old = sets.pollFirst();
            for (Path f : files) {
                if (f.getFileName().toString().startsWith(old + "_")) {
                    Files.deleteIfExists(f);
                }
            }
        }
    }

    private static double fov() throws Stopped {
        String local = System.getenv("LOCALAPPDATA");
        try {
            Matcher m = FOV.matcher(Files.readString(Path.of(local == null ? "." : local, "Frontier Developments",
                    "Elite Dangerous", "Options", "Graphics", "Settings.xml"), StandardCharsets.UTF_8));
            if (m.find()) {
                return Double.parseDouble(m.group(1));
            }
        } catch (IOException e) {
            // reported below
        }
        throw new Stopped("could not read Elite's field of view setting");
    }

    /** Short notes: they are heard at once, while speech may take a moment. */
    private static void tones(int... hertz) {
        AudioFormat format = new AudioFormat(44_100, 16, 1, true, false);
        try (SourceDataLine line = AudioSystem.getSourceDataLine(format)) {
            line.open(format);
            line.start();
            int n = 44_100 * 130 / 1000;
            for (int f : hertz) {
                byte[] b = new byte[2 * n];
                for (int i = 0; i < n; i++) {
                    double fade = Math.min(1, Math.min(i, n - i) / 400.0);
                    short v = (short) (7000 * fade * Math.sin(2 * Math.PI * f * i / 44_100));
                    b[2 * i] = (byte) v;
                    b[2 * i + 1] = (byte) (v >> 8);
                }
                line.write(b, 0, b.length);
            }
            line.drain();
        } catch (Exception e) {
            System.err.println("GenusScanService: no sound: " + e);
        }
    }
}
