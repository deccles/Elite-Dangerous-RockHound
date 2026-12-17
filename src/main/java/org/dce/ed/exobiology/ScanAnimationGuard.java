package org.dce.ed.exobiology;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import org.dce.ed.logreader.EliteEventType;
import org.dce.ed.logreader.EliteLogEvent;
import org.dce.ed.logreader.event.ScanOrganicEvent;

/**
 * Detects boarding the SRV or ship right after the genus-completing {@code ScanOrganic Analyse}.
 * <p>
 * Elite writes {@code Analyse} when the third sample registers, but if the commander embarks before the
 * scanner animation finishes the in-game scanner keeps treating that genus as the active target, so the
 * next genus shows the wrong (purple) colour. The journal has no event for this. Two observable signs:
 * <ul>
 *   <li>boarding after the third sample before {@code Analyse} was written at all (it normally follows the
 *       third {@code Sample} by about 5 seconds), or</li>
 *   <li>boarding within {@link #QUICK_BOARD} of {@code Analyse}.</li>
 * </ul>
 * <p>
 * Timestamp-driven (journal times), so it behaves the same for live events and replays.
 */
public final class ScanAnimationGuard {

    /**
     * Embark this soon after {@code Analyse} counts as boarding before the animation finished.
     * Journal times are whole seconds: 4s (2026-12-17 Tubus Compagibus) still replayed the animation on the
     * next disembark; 5s boards that night were fine.
     */
    public static final Duration QUICK_BOARD = Duration.ofSeconds(5);

    /**
     * The genus-completing scan the commander boarded too quickly after: {@code Analyse}, or the third
     * {@code Sample} when {@code analyseMissing} (Analyse never arrived before boarding).
     */
    public record QuickBoard(ScanOrganicEvent analyse, Instant boardedAt, boolean analyseMissing) {
        public long systemAddress() {
            return analyse.getSystemAddress();
        }

        public int bodyId() {
            return analyse.getBodyId();
        }
    }

    private ScanOrganicEvent lastAnalyse;
    /** Species of the current sampling run and how many samples it has (Log = 1). */
    private String runSpecies;
    private int runSamples;
    private ScanOrganicEvent thirdSample;
    private boolean thirdSampleWarned;

    /**
     * Feeds one journal event.
     *
     * @return the completed scan when this event is an {@code Embark} within {@link #QUICK_BOARD} of it
     */
    public Optional<QuickBoard> onEvent(EliteLogEvent event) {
        if (event == null) {
            return Optional.empty();
        }
        if (event instanceof ScanOrganicEvent so) {
            onScan(so);
            return Optional.empty();
        }
        if (event.getType() != EliteEventType.EMBARK) {
            return Optional.empty();
        }
        if (thirdSample != null && !thirdSampleWarned) {
            thirdSampleWarned = true;
            return Optional.of(new QuickBoard(thirdSample, event.getTimestamp(), true));
        }
        ScanOrganicEvent analyse = lastAnalyse;
        lastAnalyse = null;
        if (analyse == null || analyse.getTimestamp() == null || event.getTimestamp() == null) {
            return Optional.empty();
        }
        if (!isQuick(analyse.getTimestamp(), event.getTimestamp())) {
            return Optional.empty();
        }
        return Optional.of(new QuickBoard(analyse, event.getTimestamp(), false));
    }

    private void onScan(ScanOrganicEvent so) {
        String type = so.getScanType() == null ? "" : so.getScanType().trim();
        if (isAnalyse(so)) {
            lastAnalyse = so;
            clearRun();
            return;
        }
        lastAnalyse = null;
        String species = speciesKey(so);
        if (type.equalsIgnoreCase("Log") || species == null || !species.equals(runSpecies)) {
            clearRun();
            runSpecies = species;
            runSamples = type.equalsIgnoreCase("Log") || type.equalsIgnoreCase("Sample") ? 1 : 0;
            return;
        }
        if (type.equalsIgnoreCase("Sample")) {
            runSamples++;
            if (runSamples >= 3 && thirdSample == null) {
                thirdSample = so;
            }
        }
    }

    private void clearRun() {
        runSpecies = null;
        runSamples = 0;
        thirdSample = null;
        thirdSampleWarned = false;
    }

    private static String speciesKey(ScanOrganicEvent so) {
        String s = so.getSpeciesLocalised();
        if (s == null || s.isBlank()) {
            s = so.getSpecies();
        }
        if (s == null || s.isBlank()) {
            s = so.getGenusLocalised();
        }
        return (s == null || s.isBlank()) ? null : s.trim().toLowerCase(java.util.Locale.ROOT);
    }

    public void reset() {
        lastAnalyse = null;
        clearRun();
    }

    static boolean isQuick(Instant analyse, Instant embark) {
        Duration gap = Duration.between(analyse, embark);
        return !gap.isNegative() && gap.compareTo(QUICK_BOARD) < 0;
    }

    public static boolean isAnalyse(ScanOrganicEvent so) {
        if (so == null || so.getScanType() == null) {
            return false;
        }
        String st = so.getScanType().trim();
        return st.equalsIgnoreCase("Analyse") || st.equalsIgnoreCase("Analyze");
    }
}
