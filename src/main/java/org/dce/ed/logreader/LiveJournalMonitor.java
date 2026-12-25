package org.dce.ed.logreader;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.dce.ed.OverlayPreferences;
import org.dce.ed.logreader.event.StatusEvent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;

/**
 * Tails the latest Elite Dangerous journal file and emits EliteLogEvent
 * objects to registered listeners in (roughly) real time.
 *
 * This class does NOT replay history on startup; the UI that wants
 * history (e.g. SystemTabPanel) should use EliteJournalReader once at
 * construction time, then rely on this monitor for new events only.
 */
public final class LiveJournalMonitor {

    private static final Duration POLL_INTERVAL = Duration.ofMillis(500);
    /**
     * Released when Windows reports a journal write, so events are read within milliseconds of it (they are
     * timed by when they were read). The poll interval stays as the fallback.
     */
    private final Semaphore journalWritten = new Semaphore(0);
    private Path statusFile;

    private WatchService statusWatchService;
    private Thread statusWatcherThread;

    private Instant lastStatusTimestamp;
    private int lastStatusFlags  = Integer.MIN_VALUE;
    private int lastStatusFlags2 = Integer.MIN_VALUE;

    private Double lastStatusLatitude;
    private Double lastStatusLongitude;
    private Double lastStatusAltitude;
    private Double lastStatusHeading;
    private String lastStatusBodyName;
    private Double lastStatusPlanetRadius;
    private Integer lastStatusBodyId;
    private Long lastStatusDestSystem;
    private Integer lastStatusDestBody;
    private String lastStatusDestName;
    private String lastStatusDestNameLocalised;
    private double lastStatusFuelMain = Double.NaN;
    private double lastStatusFuelReservoir = Double.NaN;
    private double lastStatusCargo = Double.NaN;
    private long lastStatusBalance = Long.MIN_VALUE;
    private String lastStatusLegalState;
    private int lastStatusFireGroup = Integer.MIN_VALUE;
    private int lastStatusGuiFocus = Integer.MIN_VALUE;
    private int[] lastStatusPips;
    /** On-foot tool/weapon; a change alone (e.g. drawing the Genetic Sampler) is dispatched. */
    private String lastStatusSelectedWeapon;

    private static final Map<String, LiveJournalMonitor> INSTANCE = new ConcurrentHashMap<>();

    private final CopyOnWriteArrayList<Consumer<EliteLogEvent>> listeners =
            new CopyOnWriteArrayList<>();

    private final EliteLogParser parser = new EliteLogParser();

    private volatile boolean running = false;
    private Thread workerThread;

    private Instant lastJournalIoErrorLog;
    private Instant lastListenerErrorLog;
    private Instant lastParseErrorLog;
    private final Object statusPollLock = new Object();

    /** Cursor progress not yet written to disk (flushed at the end of each read pass). */
    private boolean cursorPending;
    private Path pendingCursorFile;

    private String clientKey;


    private Path journalDirectory;

    private Instant lastProcessedJournalTimestamp;
    private Instant lastCursorPersistAt;
    LiveJournalMonitor(String clientKey) {
        this.clientKey = clientKey;
    }

    /** Test hook: register a listener without starting the tail thread. */
    void addListenerWithoutStarting(Consumer<EliteLogEvent> listener) {
        listeners.add(listener);
    }

    public static LiveJournalMonitor getInstance(String clientKey) {
        // Atomic: two threads asking at once must get the same monitor, not one each.
        return INSTANCE.computeIfAbsent(clientKey, LiveJournalMonitor::new);
    }

    public void addListener(Consumer<EliteLogEvent> listener) {
        if (listener == null) {
            return;
        }
        listeners.add(listener);
        startIfNeeded();
    }

    public void removeListener(Consumer<EliteLogEvent> listener) {
        if (listener == null) {
            return;
        }
        listeners.remove(listener);
    }

    public void shutdown() {
        running = false;
        Thread t = workerThread;
        if (t != null) {
            t.interrupt();
        }

        Thread sw = statusWatcherThread;
        if (sw != null) {
            sw.interrupt();
        }
        WatchService ws = statusWatchService;
        if (ws != null) {
            try {
                ws.close();
            } catch (IOException ignored) {
            }
        }
    }

    private synchronized void startIfNeeded() {
        if (running) {
            return;
        }
        running = true;
        workerThread = new Thread(this::runLoop, "Elite-LiveJournalMonitor");
        workerThread.setDaemon(true);
        workerThread.start();
    }

    private void runLoop() {
        Path journalDir = OverlayPreferences.resolveJournalDirectory(clientKey);

        if (journalDir == null || !Files.isDirectory(journalDir) || !EliteLogFileLocator.looksLikeJournalDirectory(journalDir)) {
            System.err.println("[EDO] LiveJournalMonitor: journal directory not found. clientKey=" + clientKey
                    + " autoLogDir=" + OverlayPreferences.isAutoLogDir(clientKey)
                    + " customDir=\"" + OverlayPreferences.getCustomLogDir(clientKey) + "\"");
            running = false;
            return;
        }

        System.err.println("[EDO] LiveJournalMonitor: watching journals in \""
                + journalDir.toAbsolutePath() + "\" (clientKey=" + clientKey + ")");

        // remember Status.json in the same directory
        statusFile = journalDir.resolve("Status.json");


        journalDirectory = journalDir;
        JournalImportCursor.TailPosition tailCheckpoint = JournalImportCursor.readTailPosition(journalDirectory);
        if (tailCheckpoint != null) {
            lastProcessedJournalTimestamp = tailCheckpoint.instant;
            System.err.println("[EDO] LiveJournalMonitor: last journal timestamp (UTC): " + tailCheckpoint.instant);
        }
        // watch Status.json for immediate updates
        startStatusWatcher(journalDir);

        // Seed with the current Status.json so listeners (e.g. Biology tab) have an initial position immediately.
        pollStatusFileWithRetry();

        Path currentFile = null;
        long filePointer = 0L;
        boolean resumeFromTailCheckpoint = tailCheckpoint != null;
        boolean skipTimestampFilterOnce = false;

        while (running) {
            try {
                Path latest = findLatestJournalFile(journalDir);

                if (!Objects.equals(latest, currentFile)) {
                    if (currentFile != null && latest != null) {
                        // Elite may have appended the old file's last events (e.g. Shutdown, or the
                        // lines before a Continued split) after our previous poll. Read them before
                        // moving on, or they are never dispatched.
                        filePointer = readFromFile(currentFile, filePointer, skipTimestampFilterOnce);
                        skipTimestampFilterOnce = false;
                    }
                    currentFile = latest;

                    if (currentFile != null) {
                        System.err.println("[EDO] LiveJournalMonitor: tailing journal file \""
                                + currentFile.toAbsolutePath() + "\"");

                        if (resumeFromTailCheckpoint && tailCheckpoint.matchesFile(currentFile)) {
                            filePointer = tailCheckpoint.byteOffset;
                            resumeFromTailCheckpoint = false;
                            skipTimestampFilterOnce = filePointer > 0L;
                        } else {
                            // IMPORTANT: when the journal rotates while we're running, start at 0
                            // so we don't miss initial events that were written before our next poll.
                            filePointer = 0L;
                        }
                    } else {
                        filePointer = 0L;
                    }
                }

                if (currentFile != null) {
                    filePointer = readFromFile(currentFile, filePointer, skipTimestampFilterOnce);
                    skipTimestampFilterOnce = false;
                }

                if (statusWatcherThread == null || !statusWatcherThread.isAlive()) {
                    pollStatusFileWithRetry();
                }

                awaitJournalWrite(POLL_INTERVAL);
            } catch (Exception ex) {
                try {
                    Thread.sleep(POLL_INTERVAL.toMillis());
                } catch (InterruptedException ignored) {
                }
            }
        }
    }

    /** Waits for the next journal write, at most {@code max}; true when one was reported. */
    boolean awaitJournalWrite(Duration max) throws InterruptedException {
        boolean written = journalWritten.tryAcquire(max.toMillis(), TimeUnit.MILLISECONDS);
        // One read picks up everything written so far.
        journalWritten.drainPermits();
        return written;
    }

    private static boolean isJournalFileName(Path file) {
        String name = file.getFileName().toString();
        return name.startsWith("Journal.") && name.endsWith(".log");
    }

    synchronized void startStatusWatcher(Path journalDir) {
        if (statusWatcherThread != null) {
            return;
        }
        if (journalDir == null) {
            return;
        }

        try {
            statusWatchService = journalDir.getFileSystem().newWatchService();
            journalDir.register(
                    statusWatchService,
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY,
                    StandardWatchEventKinds.ENTRY_DELETE
            );

            statusWatcherThread = new Thread(() -> runStatusWatchLoop(journalDir), "Elite-StatusWatchService");
            statusWatcherThread.setDaemon(true);
            statusWatcherThread.start();
        } catch (IOException ex) {
            statusWatchService = null;
            statusWatcherThread = null;
        }
    }

    private void runStatusWatchLoop(Path journalDir) {
        long lastTriggerNs = 0L;

        while (running && statusWatchService != null) {
            try {
                WatchKey key = statusWatchService.take();

                boolean statusTouched = false;
                for (WatchEvent<?> event : key.pollEvents()) {
                    WatchEvent.Kind<?> kind = event.kind();
                    if (kind == StandardWatchEventKinds.OVERFLOW) {
                        continue;
                    }

                    Object ctx = event.context();
                    if (!(ctx instanceof Path)) {
                        continue;
                    }

                    Path changed = (Path) ctx;
                    if (changed != null && "Status.json".equalsIgnoreCase(changed.getFileName().toString())) {
                        statusTouched = true;
                    } else if (isJournalFileName(changed)) {
                        journalWritten.release();
                    }
                }

                // keep watch service alive
                boolean valid = key.reset();
                if (!valid) {
                    break;
                }

                if (!statusTouched) {
                    continue;
                }

                // Debounce: Elite may write Status.json in multiple steps.
                long now = System.nanoTime();
                long since = now - lastTriggerNs;
                lastTriggerNs = now;

                // If we’re getting hammered, still read, but give the writer a moment.
                if (since < 40_000_000L) { // < 40ms
                    sleepQuietly(25);
                } else {
                    sleepQuietly(10);
                }

                pollStatusFileWithRetry();

            } catch (InterruptedException ie) {
                break;
            } catch (Exception ex) {
                // If the watcher fails for any reason, fall back to polling.
                break;
            }
        }

        // mark watcher dead so the polling fallback can pick up
        statusWatcherThread = null;
        WatchService ws = statusWatchService;
        statusWatchService = null;
        if (ws != null) {
            try {
                ws.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ignored) {
            // ignore
        }
    }

    private void pollStatusFileWithRetry() {
        // Called from the watcher thread, the worker's seed poll and the polling fallback.
        // pollStatusFile compares against and updates the lastStatus* snapshot, so only one
        // thread may run it at a time or the same change is dispatched twice (or lost).
        synchronized (statusPollLock) {
            pollStatusFileWithRetryLocked();
        }
    }

    private void pollStatusFileWithRetryLocked() {
        try {
            pollStatusFile();
        } catch (RuntimeException ex) {
            // in case we read mid-write; retry once
            sleepQuietly(20);
            try {
                pollStatusFile();
            } catch (RuntimeException ignored) {
            }
        }
    }

    /**
     * Poll Status.json in the journal directory.
     * Emits a {@link StatusEvent} only when meaningful content changes — not when Elite
     * merely rewrites the file with a new {@code timestamp}.
     */
    private void pollStatusFile() {
        if (statusFile == null || !Files.isRegularFile(statusFile)) {
            return;
        }
        try {
            String json = Files.readString(statusFile, StandardCharsets.UTF_8).trim();
            if (json.isEmpty()) {
                return;
            }

            JsonObject root = JsonParser.parseString(json).getAsJsonObject();

            // timestamp (tracked for diagnostics; not a emit trigger by itself)
            Instant ts = null;
            JsonElement tsEl = root.get("timestamp");
            if (tsEl != null && !tsEl.isJsonNull()) {
                try {
                    ts = Instant.parse(tsEl.getAsString());
                } catch (Exception ignored) {
                }
            }

            int flags = getIntOrDefault(root, "Flags", 0);
            int flags2 = getIntOrDefault(root, "Flags2", 0);

            // Pips: [sys, eng, wep]
            int[] pips = new int[] { 0, 0, 0 };
            JsonElement pipsEl = root.get("Pips");
            if (pipsEl != null && pipsEl.isJsonArray()) {
                JsonArray arr = pipsEl.getAsJsonArray();
                for (int i = 0; i < Math.min(3, arr.size()); i++) {
                    try {
                        pips[i] = arr.get(i).getAsInt();
                    } catch (Exception ignored) {
                    }
                }
            }

            int fireGroup = getIntOrDefault(root, "FireGroup", 0);
            int guiFocus = getIntOrDefault(root, "GuiFocus", 0);

            double fuelMain = 0.0;
            double fuelReservoir = 0.0;
            JsonElement fuelEl = root.get("Fuel");
            if (fuelEl != null && fuelEl.isJsonObject()) {
                JsonObject fuel = fuelEl.getAsJsonObject();
                fuelMain = getDoubleOrDefault(fuel, "FuelMain", 0.0);
                fuelReservoir = getDoubleOrDefault(fuel, "FuelReservoir", 0.0);
            }

            double cargo = getDoubleOrDefault(root, "Cargo", 0.0);
            String legalState = getStringOrNull(root, "LegalState");
            long balance = getLongOrDefault(root, "Balance", 0L);

            // ---- Extra Status.json fields ----
            Double latitude = null;
            if (root.has("Latitude") && !root.get("Latitude").isJsonNull()) {
                try {
                    latitude = root.get("Latitude").getAsDouble();
                } catch (Exception ignored) {
                }
            }

            Double longitude = null;
            if (root.has("Longitude") && !root.get("Longitude").isJsonNull()) {
                try {
                    longitude = root.get("Longitude").getAsDouble();
                } catch (Exception ignored) {
                }
            }

            Double altitude = null;
            if (root.has("Altitude") && !root.get("Altitude").isJsonNull()) {
                try {
                    altitude = root.get("Altitude").getAsDouble();
                } catch (Exception ignored) {
                }
            }

            Double heading = null;
            if (root.has("Heading") && !root.get("Heading").isJsonNull()) {
                try {
                    heading = root.get("Heading").getAsDouble();
                } catch (Exception ignored) {
                }
            }

            String bodyNamePhysical = getStringOrNull(root, "BodyName");
            Integer statusBodyId = null;
            if (root.has("BodyID") && !root.get("BodyID").isJsonNull()) {
                try {
                    statusBodyId = Integer.valueOf(root.get("BodyID").getAsInt());
                } catch (Exception ignored) {
                }
            }
            String bodyName = bodyNamePhysical;

            Double planetRadius = null;
            if (root.has("PlanetRadius") && !root.get("PlanetRadius").isJsonNull()) {
                try {
                    planetRadius = root.get("PlanetRadius").getAsDouble();
                } catch (Exception ignored) {
                }
            }

            // ---- Destination block ----
            Long destSystem = null;
            Integer destBody = null;
            String destName = null;
            String destNameLocalised = null;

            JsonElement destEl = root.get("Destination");
            if (destEl != null && destEl.isJsonObject()) {
                JsonObject dest = destEl.getAsJsonObject();

                JsonElement sysEl = dest.get("System");
                if (sysEl != null && !sysEl.isJsonNull()) {
                    try {
                        destSystem = sysEl.getAsLong();
                    } catch (Exception ignored) {
                    }
                }

                JsonElement bodyEl = dest.get("Body");
                if (bodyEl != null && !bodyEl.isJsonNull()) {
                    try {
                        destBody = bodyEl.getAsInt();
                    } catch (Exception ignored) {
                    }
                }
                if (destBody != null && destBody.intValue() == 0) {
                    destBody = null;
                }

                JsonElement nameEl = dest.get("Name");
                if (nameEl != null && !nameEl.isJsonNull()) {
                    try {
                        destName = nameEl.getAsString();
                    } catch (Exception ignored) {
                    }
                }

                JsonElement nameLocEl = dest.get("Name_Localised");
                if (nameLocEl != null && !nameLocEl.isJsonNull()) {
                    try {
                        destNameLocalised = nameLocEl.getAsString();
                    } catch (Exception ignored) {
                    }
                }
            }

            if (bodyName == null || bodyName.isBlank()) {
                if (destNameLocalised != null && !destNameLocalised.isBlank()) {
                    bodyName = destNameLocalised;
                } else {
                    bodyName = destName;
                }
            }

            boolean meaningfulChange = statusMeaningfulContentChanged(
                    flags, flags2, pips, fireGroup, guiFocus,
                    fuelMain, fuelReservoir, cargo, legalState, balance,
                    latitude, longitude, altitude, heading, bodyName, planetRadius, statusBodyId,
                    destSystem, destBody, destName, destNameLocalised,
                    lastStatusFlags, lastStatusFlags2, lastStatusPips, lastStatusFireGroup, lastStatusGuiFocus,
                    lastStatusFuelMain, lastStatusFuelReservoir, lastStatusCargo, lastStatusLegalState, lastStatusBalance,
                    lastStatusLatitude, lastStatusLongitude, lastStatusAltitude, lastStatusHeading,
                    lastStatusBodyName, lastStatusPlanetRadius, lastStatusBodyId,
                    lastStatusDestSystem, lastStatusDestBody, lastStatusDestName, lastStatusDestNameLocalised);

            String selectedWeapon = null;
            if (root.has("SelectedWeapon") && !root.get("SelectedWeapon").isJsonNull()) {
                try {
                    selectedWeapon = root.get("SelectedWeapon").getAsString();
                } catch (Exception ignored) {
                }
            }
            if (!Objects.equals(selectedWeapon, lastStatusSelectedWeapon)) {
                meaningfulChange = true;
            }
            lastStatusSelectedWeapon = selectedWeapon;

            lastStatusTimestamp = ts;
            lastStatusFlags = flags;
            lastStatusFlags2 = flags2;
            lastStatusPips = pips.clone();
            lastStatusFireGroup = fireGroup;
            lastStatusGuiFocus = guiFocus;
            lastStatusFuelMain = fuelMain;
            lastStatusFuelReservoir = fuelReservoir;
            lastStatusCargo = cargo;
            lastStatusLegalState = legalState;
            lastStatusBalance = balance;
            lastStatusLatitude = latitude;
            lastStatusLongitude = longitude;
            lastStatusAltitude = altitude;
            lastStatusHeading = heading;
            lastStatusBodyName = bodyName;
            lastStatusPlanetRadius = planetRadius;
            lastStatusBodyId = statusBodyId;
            lastStatusDestSystem = destSystem;
            lastStatusDestBody = destBody;
            lastStatusDestName = destName;
            lastStatusDestNameLocalised = destNameLocalised;

            if (!meaningfulChange) {
                return;
            }

            StatusEvent event =
                    new StatusEvent(
                            ts,
                            root,
                            flags,
                            flags2,
                            pips,
                            fireGroup,
                            guiFocus,
                            fuelMain,
                            fuelReservoir,
                            cargo,
                            legalState,
                            balance,
                            latitude,
                            longitude,
                            altitude,
                            heading,
                            bodyName,
                            planetRadius,
                            destSystem,
                            destBody,
                            destName,
                            destNameLocalised,
                            bodyNamePhysical,
                            statusBodyId
                    );
            dispatch(event);
            StatusHistoryLog.append(json);

        } catch (IOException | JsonSyntaxException ex) {
            ex.printStackTrace();
        }
    }

    /**
     * True when Status.json content differs in a way listeners care about.
     * Timestamp-only rewrites from Elite must return false.
     */
    static boolean statusMeaningfulContentChanged(
            int flags, int flags2, int[] pips, int fireGroup, int guiFocus,
            double fuelMain, double fuelReservoir, double cargo, String legalState, long balance,
            Double latitude, Double longitude, Double altitude, Double heading,
            String bodyName, Double planetRadius, Integer statusBodyId,
            Long destSystem, Integer destBody, String destName, String destNameLocalised,
            int lastFlags, int lastFlags2, int[] lastPips, int lastFireGroup, int lastGuiFocus,
            double lastFuelMain, double lastFuelReservoir, double lastCargo, String lastLegalState, long lastBalance,
            Double lastLatitude, Double lastLongitude, Double lastAltitude, Double lastHeading,
            String lastBodyName, Double lastPlanetRadius, Integer lastBodyId,
            Long lastDestSystem, Integer lastDestBody, String lastDestName, String lastDestNameLocalised) {
        if (flags != lastFlags || flags2 != lastFlags2) {
            return true;
        }
        if (fireGroup != lastFireGroup || guiFocus != lastGuiFocus) {
            return true;
        }
        if (lastPips == null || pips == null || !java.util.Arrays.equals(pips, lastPips)) {
            return true;
        }
        if (Double.doubleToLongBits(fuelMain) != Double.doubleToLongBits(lastFuelMain)
                || Double.doubleToLongBits(fuelReservoir) != Double.doubleToLongBits(lastFuelReservoir)
                || Double.doubleToLongBits(cargo) != Double.doubleToLongBits(lastCargo)) {
            return true;
        }
        if (balance != lastBalance || !Objects.equals(legalState, lastLegalState)) {
            return true;
        }
        if (!Objects.equals(latitude, lastLatitude)
                || !Objects.equals(longitude, lastLongitude)
                || !Objects.equals(altitude, lastAltitude)
                || !Objects.equals(heading, lastHeading)
                || !Objects.equals(bodyName, lastBodyName)
                || !Objects.equals(planetRadius, lastPlanetRadius)
                || !Objects.equals(statusBodyId, lastBodyId)) {
            return true;
        }
        if (!Objects.equals(destSystem, lastDestSystem)
                || !Objects.equals(destBody, lastDestBody)
                || !Objects.equals(destName, lastDestName)
                || !Objects.equals(destNameLocalised, lastDestNameLocalised)) {
            return true;
        }
        return false;
    }

    private static int getIntOrDefault(JsonObject obj, String key, int def) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull()) {
            return def;
        }
        try {
            return el.getAsInt();
        } catch (Exception e) {
            return def;
        }
    }

    private static long getLongOrDefault(JsonObject obj, String key, long def) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull()) {
            return def;
        }
        try {
            return el.getAsLong();
        } catch (Exception e) {
            return def;
        }
    }

    private static double getDoubleOrDefault(JsonObject obj, String key, double def) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull()) {
            return def;
        }
        try {
            return el.getAsDouble();
        } catch (Exception e) {
            return def;
        }
    }

    private static String getStringOrNull(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull()) {
            return null;
        }
        try {
            return el.getAsString();
        } catch (Exception e) {
            return null;
        }
    }

    /** Reads complete lines from {@code startPos}, dispatches them, and returns the new offset. */
    long readFromFile(Path file, long startPos) {
        return readFromFile(file, startPos, false);
    }

    private long readFromFile(Path file, long startPos, boolean skipTimestampFilter) {
        if (!Files.isRegularFile(file)) {
            return startPos;
        }

        long newPos = startPos;

        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            raf.seek(startPos);
            long fileLength = raf.length();

            String raw;
            while (true) {
                long lineStart = raf.getFilePointer();
                raw = raf.readLine();
                if (raw == null) {
                    break;
                }
                long afterLine = raf.getFilePointer();

                // Convert from ISO-8859-1 assumption to UTF-8
                String line = new String(raw.getBytes(StandardCharsets.ISO_8859_1),
                                         StandardCharsets.UTF_8).trim();
                if (line.isEmpty()) {
                    newPos = afterLine;
                    continue;
                }

                try {
                    EliteLogEvent event = parser.parseRecord(line);
                    if (event != null) {
                        Instant ts = event.getTimestamp();
                        if (!skipTimestampFilter
                                && ts != null
                                && lastProcessedJournalTimestamp != null
                                && ts.isBefore(lastProcessedJournalTimestamp)) {
                            newPos = afterLine;
                            continue;
                        }
                        dispatch(event);
                        newPos = afterLine;
                        updateCursorIfNeeded(ts, file, newPos);
                        if (ts != null) {
                            cursorPending = true;
                            pendingCursorFile = file;
                        }
                    } else {
                        newPos = afterLine;
                    }
                } catch (RuntimeException ex) {
                    // Elite may still be writing the line: readLine() returns a torn fragment at EOF.
                    // Leave the pointer on this line so the next poll can reassemble it.
                    if (afterLine >= fileLength && !looksLikeCompleteJournalLine(line)) {
                        newPos = lineStart;
                        break;
                    }
                    // Malformed or unexpected shape (missing timestamp, JSON null, bad number...):
                    // skip it. Any exception escaping here would leave the caller's file pointer
                    // at the start of the batch and re-dispatch the same events every poll.
                    maybeLogParseError(file, line, ex);
                    newPos = afterLine;
                }
            }
        } catch (IOException ex) {
            // transient I/O – skip; retry next poll
            maybeLogJournalIoError(file, ex);
        }

        // The in-loop write is throttled to once a second, so the tail of a burst would otherwise
        // never be saved and get dispatched again after a restart (double-counted bounties).
        flushCursor(newPos);
        return newPos;
    }

    private void flushCursor(long byteOffset) {
        if (!cursorPending || lastProcessedJournalTimestamp == null) {
            return;
        }
        cursorPending = false;
        writeCursor(pendingCursorFile, byteOffset);
    }

    private void writeCursor(Path journalFile, long byteOffset) {
        lastCursorPersistAt = Instant.now();
        String fileName = journalFile != null && journalFile.getFileName() != null
                ? journalFile.getFileName().toString()
                : null;
        JournalImportCursor.write(journalDirectory,
                new JournalImportCursor.TailPosition(lastProcessedJournalTimestamp, fileName, byteOffset));
    }

    /** Test hook: where the tail cursor is written. */
    void setJournalDirectoryForTest(Path dir) {
        this.journalDirectory = dir;
    }

    private void updateCursorIfNeeded(Instant eventTimestamp, Path journalFile, long byteOffset) {
        if (eventTimestamp == null) {
            return;
        }
        if (lastProcessedJournalTimestamp == null || eventTimestamp.isAfter(lastProcessedJournalTimestamp)) {
            lastProcessedJournalTimestamp = eventTimestamp;
        }

        Instant now = Instant.now();
        if (lastCursorPersistAt != null && Duration.between(lastCursorPersistAt, now).toMillis() < 1000) {
            return;
        }
        writeCursor(journalFile, byteOffset);
    }

    private void maybeLogJournalIoError(Path file, IOException ex) {
        Instant now = Instant.now();
        if (lastJournalIoErrorLog != null && Duration.between(lastJournalIoErrorLog, now).getSeconds() < 30) {
            return;
        }
        lastJournalIoErrorLog = now;

        String msg = ex.getMessage();
        if (msg == null) {
            msg = ex.getClass().getSimpleName();
        }

        System.err.println("[EDO] LiveJournalMonitor: I/O while reading \""
                + file.toAbsolutePath() + "\": " + msg);
    }

    private void maybeLogParseError(Path file, String line, RuntimeException ex) {
        Instant now = Instant.now();
        if (lastParseErrorLog != null && Duration.between(lastParseErrorLog, now).getSeconds() < 30) {
            return;
        }
        lastParseErrorLog = now;
        String snippet = line.length() > 200 ? line.substring(0, 200) + "..." : line;
        System.err.println("[EDO] LiveJournalMonitor: skipped unparseable line in \""
                + file.getFileName() + "\" (" + ex.getClass().getSimpleName() + "): " + snippet);
    }

    private void maybeLogListenerError(RuntimeException ex) {
        Instant now = Instant.now();
        if (lastListenerErrorLog != null && Duration.between(lastListenerErrorLog, now).getSeconds() < 30) {
            return;
        }
        lastListenerErrorLog = now;

        String msg = ex.getMessage();
        if (msg == null) {
            msg = ex.getClass().getSimpleName();
        }
        System.err.println("[EDO] LiveJournalMonitor: listener failed: " + msg);
    }

    public void dispatch(EliteLogEvent event) {
        for (Consumer<EliteLogEvent> l : listeners) {
            try {
                l.accept(event);
            } catch (RuntimeException ex) {
                // don't let one bad listener break the others
                maybeLogListenerError(ex);
            }
        }
    }

    /** True when a journal line looks like a finished JSON object (not a mid-write fragment). */
    static boolean looksLikeCompleteJournalLine(String line) {
        if (line == null) {
            return false;
        }
        String t = line.trim();
        return t.length() >= 2 && t.charAt(0) == '{' && t.charAt(t.length() - 1) == '}';
    }

    private Path findLatestJournalFile(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            List<Path> candidates = s
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return name.startsWith("Journal.") && name.endsWith(".log");
                    })
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .collect(Collectors.toList());

            if (candidates.isEmpty()) {
                return null;
            }
            return candidates.get(candidates.size() - 1);
        }
    }
}
