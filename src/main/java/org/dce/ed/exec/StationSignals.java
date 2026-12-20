package org.dce.ed.exec;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.dce.ed.exec.SystemStations.Station;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * The stations in orbit that the journal has told of. The game reports no signal for those on the ground, while EDSM
 * calls some outposts in orbit planetary.
 */
final class StationSignals {

    private final Map<Long, Set<String>> inOrbit = new ConcurrentHashMap<>();

    void observe(JsonObject raw) {
        if (raw == null || !"FSSSignalDiscovered".equals(text(raw, "event"))) {
            return;
        }
        String type = text(raw, "SignalType");
        String name = text(raw, "SignalName");
        JsonElement system = raw.get("SystemAddress");
        if (name.isEmpty() || system == null || !system.isJsonPrimitive() || type.equals("StationMegaShip")
                || !type.equals("Outpost") && !type.startsWith("Station")) {
            return;
        }
        inOrbit.computeIfAbsent(system.getAsLong(), k -> ConcurrentHashMap.newKeySet()).add(key(name));
    }

    /** The same stations, those seen in orbit marked so. */
    List<Station> corrected(long systemAddress, List<Station> stations) {
        Set<String> names = inOrbit.getOrDefault(systemAddress, Set.of());
        return stations.stream().map(s -> s.ground() && names.contains(key(s.name()))
                ? new Station(s.name(), false, s.body(), s.distanceLs(), s.maybe(), s.near()) : s).toList();
    }

    private static String key(String name) {
        return name.trim().toLowerCase(Locale.ROOT);
    }

    private static String text(JsonObject o, String field) {
        JsonElement e = o.get(field);
        return e == null || !e.isJsonPrimitive() ? "" : e.getAsString();
    }
}
