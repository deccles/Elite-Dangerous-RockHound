package org.dce.ed.exobiology;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import org.dce.ed.logreader.EliteEventType;
import org.dce.ed.logreader.EliteLogEvent;
import org.dce.ed.logreader.event.ScanOrganicEvent;
import org.dce.ed.logreader.event.StatusEvent;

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
 * An interrupted animation replays from the start each time the Genetic Sampler is drawn, and can be cut short
 * again. It only counts as finished once the sampler has stayed out for {@link #REPLAY} (or registers a new scan).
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
     * How long the sampler must stay out for a replayed animation to finish. Recorded replays wrote the missing
     * {@code Analyse} 6-7s after the draw (2026-12-17, -22, -24), plus {@link #QUICK_BOARD} for the rest.
     */
    public static final Duration REPLAY = Duration.ofSeconds(12);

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
    /** Interrupted completion whose animation has not finished since. */
    private QuickBoard unfinished;
    /** When the sampler now in hand was drawn; null when it is put away. */
    private Instant drawnAt;
    /** Latest draw since the last boarding; kept when the sampler is put away, which Elite often reports first. */
    private Instant drawnThisOuting;
    private Instant finishedDraw;

    /**
     * Feeds one journal event.
     *
     * @return the completed scan when this event is an {@code Embark} that cut its animation short, whether the
     *         original one or a replay
     */
    public Optional<QuickBoard> onEvent(EliteLogEvent event) {
        if (event == null) {
            return Optional.empty();
        }
        if (event instanceof StatusEvent status) {
            onStatus(status);
            return Optional.empty();
        }
        if (event instanceof ScanOrganicEvent so) {
            onScan(so);
            return Optional.empty();
        }
        if (event.getType() != EliteEventType.EMBARK) {
            return Optional.empty();
        }
        finishReplayIfHeldLongEnough(event.getTimestamp());
        boolean replayCutShort = drawnThisOuting != null && unfinished != null
                && unfinished.boardedAt() != null && drawnThisOuting.isAfter(unfinished.boardedAt());
        drawnAt = null;
        drawnThisOuting = null;
        Optional<QuickBoard> hit = onEmbark(event);
        if (hit.isPresent()) {
            unfinished = hit.get();
        } else if (replayCutShort && unfinished != null) {
            unfinished = new QuickBoard(unfinished.analyse(), event.getTimestamp(), unfinished.analyseMissing());
            hit = Optional.of(unfinished);
        }
        return hit;
    }

    /**
     * Draw time of the latest sampler draw whose animation had time to finish. Completions interrupted before
     * it are resolved.
     */
    public Optional<Instant> finishedDraw() {
        return Optional.ofNullable(finishedDraw);
    }

    private void onStatus(StatusEvent status) {
        Instant now = status.getTimestamp();
        if (now == null) {
            return;
        }
        // Before looking at the weapon: putting the sampler away is often the first status after it finished.
        finishReplayIfHeldLongEnough(now);
        if (!BioScannerDrawn.isSamplerDrawn(status)) {
            drawnAt = null;
        } else if (drawnAt == null) {
            drawnAt = now;
            drawnThisOuting = now;
        }
    }

    private void finishReplayIfHeldLongEnough(Instant now) {
        if (drawnAt != null && now != null && Duration.between(drawnAt, now).compareTo(REPLAY) >= 0) {
            finishReplay();
        }
    }

    private void finishReplay() {
        if (drawnAt == null) {
            return;
        }
        finishedDraw = drawnAt;
        if (unfinished != null && !unfinished.analyseMissing()
                && unfinished.boardedAt() != null && unfinished.boardedAt().isBefore(drawnAt)) {
            unfinished = null;
        }
    }

    private Optional<QuickBoard> onEmbark(EliteLogEvent event) {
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
            unfinished = null;
            clearRun();
            return;
        }
        // The scanner takes a new sample only once the old animation is over.
        finishReplay();
        unfinished = null;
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
        unfinished = null;
        drawnAt = null;
        drawnThisOuting = null;
        finishedDraw = null;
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
