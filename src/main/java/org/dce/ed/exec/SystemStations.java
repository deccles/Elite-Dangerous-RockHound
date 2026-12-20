package org.dce.ed.exec;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.dce.ed.edsm.SystemStationsResponse;
import org.dce.ed.util.EdsmClient;

/**
 * The stations of a system as EDSM knows them, for the list of its bodies: the journal does not say what a station
 * orbits. Fleet carriers, mega ships and construction sites are left out.
 */
public final class SystemStations {

    /**
     * @param ground     on a planet or moon rather than in orbit
     * @param body       full name of what it orbits or stands on, or "" when that is not known
     * @param distanceLs from the main star, or null
     * @param maybe      the bodies it can be at, to be shown, when {@code body} is not known; else ""
     * @param near       full names of the planets that those are or circle
     */
    public record Station(String name, boolean ground, String body, Double distanceLs, String maybe,
            List<String> near) {

        public Station(String name, boolean ground, String body) {
            this(name, ground, body, null);
        }

        Station(String name, boolean ground, String body, Double distanceLs) {
            this(name, ground, body, distanceLs, "", List.of());
        }

        Station at(String where) {
            return new Station(name, ground, where, distanceLs);
        }

        Station maybeAt(String labels, List<String> planets) {
            return new Station(name, ground, body, distanceLs, labels, planets);
        }

        /** For RoboHound's fleet-carrier-jump: the planets to look around, and the station to find there. */
        String toFind() {
            return String.join(" / ", near) + " / " + name;
        }
    }

    /** @param failed EDSM did not answer, so there may be stations */
    public record Known(List<Station> stations, boolean failed) {
        static final Known NOTHING = new Known(List.of(), false);
    }

    /** Asks EDSM; not on the event thread. */
    interface Source {
        SystemStationsResponse get(String system) throws Exception;
    }

    private final Source source;
    private final Map<String, Known> known = new ConcurrentHashMap<>();
    private final Set<String> asking = ConcurrentHashMap.newKeySet();

    public SystemStations() {
        this(system -> new EdsmClient().getSystemStations(system));
    }

    SystemStations(Source source) {
        this.source = source;
    }

    /** What is known now, at once. */
    public Known known(String system) {
        return known.getOrDefault(key(system), Known.NOTHING);
    }

    /**
     * Asks EDSM in the background (its client keeps the answers for a day); {@code changed} runs on that thread when
     * the answer differs from what was known.
     */
    public void refresh(String system, Runnable changed) {
        String key = key(system);
        if (key.isEmpty() || !asking.add(key)) {
            return;
        }
        Thread t = new Thread(() -> {
            boolean news;
            try {
                news = ask(system);
            } finally {
                asking.remove(key);
            }
            if (news) {
                changed.run();
            }
        }, "edo-system-stations");
        t.setDaemon(true);
        t.start();
    }

    /** Whether the answer differs from what was known. */
    boolean ask(String system) {
        Known before = known(system);
        Known now;
        try {
            now = new Known(of(source.get(system.trim())), false);
        } catch (Exception ex) {
            now = before.stations().isEmpty() ? new Known(List.of(), true) : before;
        }
        known.put(key(system), now);
        return !now.equals(before);
    }

    private static String key(String system) {
        return lower(system).trim();
    }

    static List<Station> of(SystemStationsResponse answer) {
        if (answer == null || answer.getStations() == null) {
            return List.of();
        }
        List<SystemStationsResponse.Station> all = new ArrayList<>(answer.getStations());
        // Ports and outposts before settlements, which can be many.
        all.sort(Comparator.comparing(s -> lower(s.getType()).contains("settlement")));
        List<Station> out = new ArrayList<>();
        for (SystemStationsResponse.Station s : all) {
            String type = lower(s.getType());
            boolean ground = type.contains("planetary") || type.contains("settlement");
            boolean orbital = type.contains("starport") || type.contains("outpost") || type.contains("asteroid");
            String name = s.getName() == null ? "" : s.getName().trim();
            if (!ground && !orbital || name.isEmpty() || type.contains("construction")
                    || lower(name).contains("construction site")) {
                continue;
            }
            String body = s.getBody() == null || s.getBody().getName() == null ? "" : s.getBody().getName().trim();
            out.add(new Station(name, ground, body, s.getDistanceToArrival()));
        }
        return List.copyOf(out);
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }
}
