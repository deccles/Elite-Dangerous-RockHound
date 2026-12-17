package org.dce.ed.exobiology;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;

import org.dce.ed.logreader.EliteLogEvent;
import org.dce.ed.logreader.EliteLogParser;
import org.junit.jupiter.api.Test;

class ScanAnimationGuardTest {

    private static final EliteLogParser PARSER = new EliteLogParser();

    static EliteLogEvent scan(String time, String type, String genus, String species, int body) {
        return PARSER.parseRecord("{ \"timestamp\":\"" + time + "\", \"event\":\"ScanOrganic\", \"ScanType\":\"" + type
                + "\", \"Genus_Localised\":\"" + genus + "\", \"Species_Localised\":\"" + species
                + "\", \"SystemAddress\":1831174408907, \"Body\":" + body + " }");
    }

    static EliteLogEvent embark(String time, int body) {
        return PARSER.parseRecord("{ \"timestamp\":\"" + time + "\", \"event\":\"Embark\", \"SRV\":true,"
                + " \"SystemAddress\":1831174408907, \"BodyID\":" + body + ", \"OnPlanet\":true }");
    }

    static EliteLogEvent disembark(String time, int body) {
        return PARSER.parseRecord("{ \"timestamp\":\"" + time + "\", \"event\":\"Disembark\", \"SRV\":true,"
                + " \"SystemAddress\":1831174408907, \"BodyID\":" + body + ", \"OnPlanet\":true }");
    }

    @Test
    void embarkOneSecondAfterAnalyse_isQuickBoard() {
        ScanAnimationGuard guard = new ScanAnimationGuard();
        guard.onEvent(scan("2026-12-17T02:44:27Z", "Sample", "Bacterium", "Bacterium Aurasus", 37));
        guard.onEvent(scan("2026-12-17T02:44:32Z", "Analyse", "Bacterium", "Bacterium Aurasus", 37));

        Optional<ScanAnimationGuard.QuickBoard> hit = guard.onEvent(embark("2026-12-17T02:44:33Z", 37));

        assertTrue(hit.isPresent());
        assertEquals(37, hit.get().bodyId());
        assertEquals("Bacterium Aurasus", hit.get().analyse().getSpeciesLocalised());
    }

    /** 2026-12-17 BC 1 e: third sample at 04:19:56, boarded 04:19:59, Analyse never written. */
    @Test
    void embarkAfterThirdSampleBeforeAnalyse_isQuickBoard() {
        ScanAnimationGuard guard = new ScanAnimationGuard();
        guard.onEvent(scan("2026-12-17T04:17:25Z", "Log", "Frutexa", "Frutexa Acus", 38));
        assertFalse(guard.onEvent(embark("2026-12-17T04:17:37Z", 38)).isPresent());
        guard.onEvent(disembark("2026-12-17T04:17:59Z", 38));
        guard.onEvent(scan("2026-12-17T04:18:16Z", "Sample", "Frutexa", "Frutexa Acus", 38));
        assertFalse(guard.onEvent(embark("2026-12-17T04:18:24Z", 38)).isPresent());
        guard.onEvent(disembark("2026-12-17T04:19:29Z", 38));
        guard.onEvent(scan("2026-12-17T04:19:56Z", "Sample", "Frutexa", "Frutexa Acus", 38));

        Optional<ScanAnimationGuard.QuickBoard> hit = guard.onEvent(embark("2026-12-17T04:19:59Z", 38));

        assertTrue(hit.isPresent());
        assertTrue(hit.get().analyseMissing());
        assertEquals("Frutexa Acus", hit.get().analyse().getSpeciesLocalised());
        // Warns once, not on every later boarding.
        guard.onEvent(disembark("2026-12-17T04:25:00Z", 38));
        assertFalse(guard.onEvent(embark("2026-12-17T04:25:10Z", 38)).isPresent());
    }

    @Test
    void thirdSampleThenAnalyseThenSlowBoard_isFine() {
        ScanAnimationGuard guard = new ScanAnimationGuard();
        guard.onEvent(scan("2026-12-17T02:40:12Z", "Log", "Tubus", "Tubus Compagibus", 37));
        guard.onEvent(scan("2026-12-17T02:41:00Z", "Sample", "Tubus", "Tubus Compagibus", 37));
        guard.onEvent(scan("2026-12-17T02:41:18Z", "Sample", "Tubus", "Tubus Compagibus", 37));
        guard.onEvent(scan("2026-12-17T02:41:23Z", "Analyse", "Tubus", "Tubus Compagibus", 37));

        assertFalse(guard.onEvent(embark("2026-12-17T02:41:28Z", 37)).isPresent());
    }

    /** 2026-12-17 BC 1 e: boarded 4s after Analyse; the animation replayed on the next disembark. */
    @Test
    void embarkFourSecondsAfterAnalyse_isQuickBoard() {
        ScanAnimationGuard guard = new ScanAnimationGuard();
        guard.onEvent(scan("2026-12-17T04:36:36Z", "Sample", "Tubus", "Tubus Compagibus", 38));
        guard.onEvent(scan("2026-12-17T04:36:41Z", "Analyse", "Tubus", "Tubus Compagibus", 38));

        Optional<ScanAnimationGuard.QuickBoard> hit = guard.onEvent(embark("2026-12-17T04:36:45Z", 38));

        assertTrue(hit.isPresent());
        assertFalse(hit.get().analyseMissing());
    }

    @Test
    void embarkFiveSecondsAfterAnalyse_isFine() {
        ScanAnimationGuard guard = new ScanAnimationGuard();
        guard.onEvent(scan("2026-12-17T02:41:23Z", "Analyse", "Tubus", "Tubus Compagibus", 37));

        assertFalse(guard.onEvent(embark("2026-12-17T02:41:28Z", 37)).isPresent());
    }

    @Test
    void embarkAfterFirstOrSecondSample_neverWarns() {
        ScanAnimationGuard guard = new ScanAnimationGuard();
        guard.onEvent(scan("2026-12-17T02:42:43Z", "Log", "Bacterium", "Bacterium Aurasus", 37));
        assertFalse(guard.onEvent(embark("2026-12-17T02:42:44Z", 37)).isPresent());

        guard.onEvent(scan("2026-12-17T02:43:44Z", "Sample", "Bacterium", "Bacterium Aurasus", 37));
        assertFalse(guard.onEvent(embark("2026-12-17T02:43:45Z", 37)).isPresent());
    }

    @Test
    void onlyFirstEmbarkAfterAnalyseCounts() {
        ScanAnimationGuard guard = new ScanAnimationGuard();
        guard.onEvent(scan("2026-12-17T02:44:32Z", "Analyse", "Bacterium", "Bacterium Aurasus", 37));
        assertTrue(guard.onEvent(embark("2026-12-17T02:44:33Z", 37)).isPresent());
        guard.onEvent(disembark("2026-12-17T02:44:34Z", 37));

        assertFalse(guard.onEvent(embark("2026-12-17T02:44:35Z", 37)).isPresent());
    }
}
