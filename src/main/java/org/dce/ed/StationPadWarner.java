package org.dce.ed;

import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import org.dce.ed.ardent.ArdentClient;
import org.dce.ed.logreader.EliteEventType;
import org.dce.ed.logreader.EliteLogEvent;
import org.dce.ed.logreader.event.LoadGameEvent;
import org.dce.ed.logreader.event.LoadoutEvent;
import org.dce.ed.logreader.event.StatusEvent;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Warns when the targeted station ({@code Status.json Destination}) has no landing pad large
 * enough for the current ship.
 * <p>
 * Station pad sizes come from {@code Docked.LandingPads} seen this session, then Ardent's
 * per-system station list (cached per system). Unknown ships or stations never warn.
 */
public final class StationPadWarner {

    /** Fetches Ardent's station list JSON for a system address. */
    @FunctionalInterface
    interface StationListFetcher {
        String fetch(long systemAddress) throws IOException;
    }

    private static final StationPadWarner INSTANCE = new StationPadWarner(
            address -> new ArdentClient().get("/system/address/" + address + "/stations"),
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "station-pad-lookup");
                t.setDaemon(true);
                return t;
            }));

    public static StationPadWarner getInstance() {
        return INSTANCE;
    }

    private final StationListFetcher fetcher;
    private final Executor executor;
    /** systemAddress → (lower-case station name → max pad size). */
    private final Map<Long, Map<String, Integer>> padsBySystem = new ConcurrentHashMap<>();
    private final Map<Long, Map<String, Integer>> dockedPads = new ConcurrentHashMap<>();

    private volatile String currentShipType = "";
    private volatile String lastTargetKey = "";
    private volatile Consumer<String> warningCallback;

    StationPadWarner(StationListFetcher fetcher, Executor executor) {
        this.fetcher = fetcher;
        this.executor = executor;
    }

    public void setWarningCallback(Consumer<String> callback) {
        this.warningCallback = callback;
    }

    /** Overlay status line, e.g. {@code Can't dock at Jameson Memorial: Medium pads only, Anaconda needs Large}. */
    static String tooSmallMessage(String station, int stationPad, String shipType, int shipPad) {
        return "Can't dock at " + station + ": " + ShipPadSize.label(stationPad) + " pads only, "
                + ShipTypeNames.display(shipType) + " needs " + ShipPadSize.label(shipPad);
    }

    public void applyJournalEvent(EliteLogEvent event) {
        if (event == null) {
            return;
        }
        if (event instanceof LoadGameEvent lg) {
            rememberShip(lg.getShip());
        } else if (event instanceof LoadoutEvent lo) {
            rememberShip(lo.getShip());
        } else if (event.getType() == EliteEventType.DOCKED) {
            rememberDockedPads(event.getRawJson());
        } else if (event instanceof StatusEvent se) {
            onTarget(se.getDestinationSystem(), se.getDestinationDisplayName());
        }
    }

    void rememberShip(String shipType) {
        if (shipType != null && !shipType.isBlank() && !shipType.trim().equalsIgnoreCase(currentShipType)) {
            currentShipType = shipType.trim();
            // Re-check the current target with the new ship.
            lastTargetKey = "";
        }
    }

    void onTarget(Long systemAddress, String stationName) {
        if (systemAddress == null || stationName == null || stationName.isBlank()) {
            lastTargetKey = "";
            return;
        }
        String name = stationName.trim();
        String key = systemAddress + "|" + name.toLowerCase(Locale.ROOT) + "|" + currentShipType;
        if (key.equals(lastTargetKey)) {
            return;
        }
        lastTargetKey = key;
        String ship = currentShipType;
        int shipPad = ShipPadSize.forShip(ship);
        if (shipPad <= ShipPadSize.SMALL) {
            // Every station has small pads; unknown ships are never warned about.
            return;
        }
        Integer known = lookup(dockedPads, systemAddress, name);
        if (known == null) {
            known = lookup(padsBySystem, systemAddress, name);
        }
        if (known != null || padsBySystem.containsKey(systemAddress)) {
            check(key, name, known, ship, shipPad);
            return;
        }
        executor.execute(() -> {
            loadSystem(systemAddress);
            check(key, name, lookup(padsBySystem, systemAddress, name), ship, shipPad);
        });
    }

    private void check(String key, String station, Integer stationPad, String ship, int shipPad) {
        if (stationPad == null || stationPad <= 0 || stationPad >= shipPad || !key.equals(lastTargetKey)) {
            return;
        }
        Consumer<String> cb = warningCallback;
        if (cb != null) {
            cb.accept(tooSmallMessage(station, stationPad, ship, shipPad));
        }
    }

    private void loadSystem(long systemAddress) {
        if (padsBySystem.containsKey(systemAddress)) {
            return;
        }
        try {
            padsBySystem.put(systemAddress, parseStationPads(fetcher.fetch(systemAddress)));
        } catch (IOException | RuntimeException ex) {
            // Offline or unknown system: no warning, retry on the next target change.
        }
    }

    private static Integer lookup(Map<Long, Map<String, Integer>> source, long systemAddress, String name) {
        Map<String, Integer> pads = source.get(systemAddress);
        return pads == null ? null : pads.get(name.toLowerCase(Locale.ROOT));
    }

    static Map<String, Integer> parseStationPads(String json) {
        Map<String, Integer> out = new ConcurrentHashMap<>();
        JsonElement root = JsonParser.parseString(json);
        if (!root.isJsonArray()) {
            return out;
        }
        for (JsonElement element : root.getAsJsonArray()) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject o = element.getAsJsonObject();
            if (!o.has("stationName") || o.get("stationName").isJsonNull()
                    || !o.has("maxLandingPadSize") || o.get("maxLandingPadSize").isJsonNull()) {
                continue;
            }
            out.put(o.get("stationName").getAsString().trim().toLowerCase(Locale.ROOT),
                    o.get("maxLandingPadSize").getAsInt());
        }
        return out;
    }

    void rememberDockedPads(JsonObject raw) {
        if (raw == null || !raw.has("SystemAddress") || !raw.has("StationName")
                || !raw.has("LandingPads") || !raw.get("LandingPads").isJsonObject()) {
            return;
        }
        try {
            JsonObject pads = raw.getAsJsonObject("LandingPads");
            int max = count(pads, "Large") > 0 ? ShipPadSize.LARGE
                    : count(pads, "Medium") > 0 ? ShipPadSize.MEDIUM
                    : count(pads, "Small") > 0 ? ShipPadSize.SMALL
                    : 0;
            if (max == 0) {
                return;
            }
            dockedPads.computeIfAbsent(raw.get("SystemAddress").getAsLong(), k -> new ConcurrentHashMap<>())
                    .put(raw.get("StationName").getAsString().trim().toLowerCase(Locale.ROOT), max);
        } catch (RuntimeException ignored) {
            // Malformed Docked event: ignore.
        }
    }

    private static int count(JsonObject pads, String size) {
        return pads.has(size) && !pads.get(size).isJsonNull() ? pads.get(size).getAsInt() : 0;
    }

    /** Clears ship, target, and caches (tests / session reset). */
    void resetState() {
        currentShipType = "";
        lastTargetKey = "";
        padsBySystem.clear();
        dockedPads.clear();
    }
}
