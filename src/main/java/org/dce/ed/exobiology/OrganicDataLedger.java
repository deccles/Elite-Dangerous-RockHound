package org.dce.ed.exobiology;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.dce.ed.logreader.EliteEventType;
import org.dce.ed.logreader.EliteJournalReader;
import org.dce.ed.logreader.EliteLogEvent;
import org.dce.ed.logreader.event.ScanOrganicEvent;

/**
 * Which exobiology scans the commander is carrying unsold, and which a death wiped.
 * <p>
 * Samples stay on the commander until sold. {@code Died} loses them all, whether in the ship, the SRV/Nomad or on
 * foot; the journal does not list what was lost. {@code Resurrect} alone (e.g. {@code handin}) loses nothing.
 */
public final class OrganicDataLedger {

    /** Journal events the ledger needs. */
    public static final Set<String> EVENT_NAMES = Set.of("ScanOrganic", "SellOrganicData", "Died");

    /** One species on one body; {@code complete} once {@code Analyse} was written. */
    public record Sample(long systemAddress, int bodyId, String displayName, boolean complete) {
        private String key() {
            return systemAddress + "|" + bodyId + "|" + displayName;
        }
    }

    private final Map<String, Sample> held = new LinkedHashMap<>();
    private final Map<String, Sample> lost = new LinkedHashMap<>();
    /** Lost species being sampled again but not complete yet, with the samples taken since. */
    private final Map<String, Integer> restarted = new LinkedHashMap<>();
    private boolean boundarySeen;
    private Instant lastBoundary;

    public void onEvent(EliteLogEvent event) {
        if (event == null) {
            return;
        }
        if (event instanceof ScanOrganicEvent so) {
            String name = displayName(so);
            if (name == null) {
                return;
            }
            Sample s = new Sample(so.getSystemAddress(), so.getBodyId(), name, isAnalyse(so));
            if (s.complete()) {
                restarted.remove(s.key());
            } else if (lost.containsKey(s.key()) || restarted.containsKey(s.key())) {
                boolean first = "Log".equalsIgnoreCase(so.getScanType());
                restarted.merge(s.key(), Integer.valueOf(1), (n, one) -> first ? one : Math.min(3, n + one));
            }
            lost.remove(s.key());
            Sample before = held.get(s.key());
            if (before == null || !before.complete()) {
                held.put(s.key(), s);
            }
        } else if (event.getType() == EliteEventType.SELL_ORGANIC_DATA) {
            held.clear();
            restarted.clear();
            markBoundary(event);
        } else if (event.getType() == EliteEventType.DIED) {
            lost.putAll(held);
            held.clear();
            restarted.clear();
            markBoundary(event);
        }
    }

    private void markBoundary(EliteLogEvent event) {
        boundarySeen = true;
        lastBoundary = event.getTimestamp();
    }

    /** Scanned since the last sale or death. */
    public List<Sample> held() {
        return new ArrayList<>(held.values());
    }

    /** Wiped by a death and not scanned again since. */
    public List<Sample> lost() {
        return new ArrayList<>(lost.values());
    }

    /** Lost species being sampled again but not complete yet → samples taken since the death. */
    public Map<Sample, Integer> restarted() {
        Map<Sample, Integer> out = new LinkedHashMap<>();
        restarted.forEach((key, n) -> out.put(held.get(key), n));
        return out;
    }

    /** True once a sale or death was seen, so {@link #held()} is everything the commander carries. */
    public boolean isBoundarySeen() {
        return boundarySeen;
    }

    public Instant lastBoundary() {
        return lastBoundary;
    }

    /**
     * Rebuilds the ledger from the journals, reading back only as far as the last sale.
     *
     * @param before only events before this instant count; {@code null} for everything
     */
    public static OrganicDataLedger fromJournals(Path journalDirectory, Instant before) throws IOException {
        EliteJournalReader reader = new EliteJournalReader(journalDirectory);
        List<Path> files = reader.listJournalPaths();
        List<EliteLogEvent> events = new ArrayList<>();
        for (int i = files.size() - 1; i >= 0; i--) {
            boolean sale = false;
            for (EliteLogEvent e : reader.readEventsFromJournalFile(files.get(i), EVENT_NAMES)) {
                if (e.getTimestamp() == null || (before != null && !e.getTimestamp().isBefore(before))) {
                    continue;
                }
                events.add(e);
                sale |= e.getType() == EliteEventType.SELL_ORGANIC_DATA;
            }
            if (sale) {
                break;
            }
        }
        events.sort(Comparator.comparing(EliteLogEvent::getTimestamp));
        OrganicDataLedger ledger = new OrganicDataLedger();
        events.forEach(ledger::onEvent);
        return ledger;
    }

    /** Species names per body for one system. */
    public static Map<Integer, List<String>> namesByBody(Collection<Sample> samples, long systemAddress) {
        Map<Integer, List<String>> out = new LinkedHashMap<>();
        for (Sample s : samples) {
            if (s.systemAddress() == systemAddress) {
                out.computeIfAbsent(Integer.valueOf(s.bodyId()), k -> new ArrayList<>()).add(s.displayName());
            }
        }
        return out;
    }

    private static boolean isAnalyse(ScanOrganicEvent e) {
        String st = e.getScanType() == null ? "" : e.getScanType().trim();
        return "Analyse".equalsIgnoreCase(st) || "Analyze".equalsIgnoreCase(st);
    }

    /** "Genus Species" as stored on {@link org.dce.ed.state.BodyInfo}. */
    private static String displayName(ScanOrganicEvent e) {
        String genus = firstNonBlank(e.getGenusLocalised(), e.getGenus());
        String species = firstNonBlank(e.getSpeciesLocalised(), e.getSpecies());
        if (genus.isEmpty()) {
            return null;
        }
        if (species.startsWith(genus + " ")) {
            species = species.substring(genus.length() + 1).trim();
        }
        return species.isEmpty() ? genus : genus + " " + species;
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a.trim();
        }
        return b == null ? "" : b.trim();
    }
}
