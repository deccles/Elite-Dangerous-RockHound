package org.dce.ed;

import java.util.Optional;
import java.util.function.Consumer;

import org.dce.ed.cache.SystemCache;
import org.dce.ed.exobiology.ScanAnimationGuard;
import org.dce.ed.logreader.EliteLogEvent;

/**
 * Live warning when the commander boards right after the genus-completing {@code ScanOrganic Analyse},
 * before the scanner animation finished (the in-game scanner then keeps the old genus as its target).
 */
public final class ScanAnimationWarner {

    public static final String QUICK_BOARD_SPEECH =
            "Did you forget to let the scan animation finish again Commander?";

    private static final ScanAnimationWarner INSTANCE = new ScanAnimationWarner();

    public static ScanAnimationWarner getInstance() {
        return INSTANCE;
    }

    private final ScanAnimationGuard guard = new ScanAnimationGuard();
    private volatile Consumer<ScanAnimationGuard.QuickBoard> warningCallback;

    private ScanAnimationWarner() {
    }

    public void setWarningCallback(Consumer<ScanAnimationGuard.QuickBoard> callback) {
        this.warningCallback = callback;
    }

    void resetState() {
        guard.reset();
    }

    /**
     * Feeds one live journal event.
     *
     * @return the completed scan when the warning fires
     */
    public synchronized Optional<ScanAnimationGuard.QuickBoard> applyJournalEvent(EliteLogEvent event) {
        if (SystemCache.isBulkSystemWrite()) {
            return Optional.empty();
        }
        java.time.Duration gapBefore = guard.lastBoardGap();
        Optional<ScanAnimationGuard.QuickBoard> hit = guard.onEvent(event);
        java.time.Duration gap = guard.lastBoardGap();
        if (gap != null && gap != gapBefore && gap.toSeconds() < 15) {
            // For tuning QUICK_BOARD: the journal itself only has whole seconds.
            System.err.println("[EDO] Bio scanner stayed out " + gap.toMillis() + " ms after the scan completed"
                    + (hit.isPresent() ? " (warned)" : ""));
        }
        Consumer<ScanAnimationGuard.QuickBoard> cb = warningCallback;
        if (hit.isPresent() && cb != null) {
            cb.accept(hit.get());
        }
        return hit;
    }

    /** Overlay status line, e.g. {@code Boarded before the Bacterium Aurasus scan finished}. */
    public static String statusMessage(ScanAnimationGuard.QuickBoard qb) {
        String name = null;
        if (qb != null && qb.analyse() != null) {
            name = qb.analyse().getSpeciesLocalised();
            if (name == null || name.isBlank()) {
                name = qb.analyse().getGenusLocalised();
            }
        }
        if (name == null || name.isBlank()) {
            return "Boarded before the scan animation finished";
        }
        return "Boarded before the " + name.trim() + " scan finished";
    }
}
