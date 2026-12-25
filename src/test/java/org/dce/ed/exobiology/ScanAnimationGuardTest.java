package org.dce.ed.exobiology;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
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
        // Without drawing the sampler again, later boardings stay quiet.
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

    /** 2026-12-17 BC 1 e: boarded 4s after Analyse, but put the sampler away after 1s; the animation replayed. */
    @Test
    void samplerPutAwayOneSecondAfterAnalyse_isQuickBoard() {
        ScanAnimationGuard guard = new ScanAnimationGuard();
        guard.onEvent(status("2026-12-17T04:36:19Z", true));
        guard.onEvent(scan("2026-12-17T04:36:36Z", "Sample", "Tubus", "Tubus Compagibus", 38));
        guard.onEvent(scan("2026-12-17T04:36:41Z", "Analyse", "Tubus", "Tubus Compagibus", 38));
        guard.onEvent(status("2026-12-17T04:36:42Z", false));

        Optional<ScanAnimationGuard.QuickBoard> hit = guard.onEvent(embark("2026-12-17T04:36:45Z", 38));

        assertTrue(hit.isPresent());
        assertFalse(hit.get().analyseMissing());
    }

    /** False warnings on 2026-12-25: sampler still in hand when boarding 4s and 2s after Analyse. */
    @Test
    void samplerInHandForTwoSecondsAfterAnalyse_isFine() {
        ScanAnimationGuard guard = new ScanAnimationGuard();
        guard.onEvent(status("2026-12-25T04:23:52Z", true));
        guard.onEvent(scan("2026-12-25T04:24:08Z", "Analyse", "Osseus", "Osseus Spiralis", 5));
        assertFalse(guard.onEvent(embark("2026-12-25T04:24:12Z", 5)).isPresent());

        guard.onEvent(status("2026-12-25T04:35:13Z", true));
        guard.onEvent(scan("2026-12-25T04:35:27Z", "Analyse", "Stratum", "Stratum Tectonicas", 5));
        assertFalse(guard.onEvent(embark("2026-12-25T04:35:29Z", 5)).isPresent());
    }

    /** Status.json can be read before the journal line that was written first. */
    @Test
    void putAwayStatusReadBeforeAnalyse_stillCounts() {
        ScanAnimationGuard guard = new ScanAnimationGuard();
        guard.onEvent(status("2026-12-17T04:36:19Z", true));
        guard.onEvent(status("2026-12-17T04:36:42Z", false));
        guard.onEvent(scan("2026-12-17T04:36:41Z", "Analyse", "Tubus", "Tubus Compagibus", 38));

        assertTrue(guard.onEvent(embark("2026-12-17T04:36:45Z", 38)).isPresent());
    }

    @Test
    void putAwayTooSoonThenDrawnAgain_dependsOnTheReplay() {
        for (boolean finished : new boolean[] { false, true }) {
            ScanAnimationGuard guard = new ScanAnimationGuard();
            guard.onEvent(status("2026-12-17T04:36:19Z", true));
            guard.onEvent(scan("2026-12-17T04:36:41Z", "Analyse", "Tubus", "Tubus Compagibus", 38));
            guard.onEvent(status("2026-12-17T04:36:42Z", false));
            guard.onEvent(status("2026-12-17T04:36:50Z", true));
            String boarded = finished ? "2026-12-17T04:36:59Z" : "2026-12-17T04:36:55Z";
            assertEquals(!finished, guard.onEvent(embark(boarded, 38)).isPresent());
        }
    }

    @Test
    void liveTimingRefinesAWholeSecondJournalGap() {
        Duration journal = Duration.ofSeconds(2);
        // 2026-12-25 05:41:03 Osseus Spiralis: cut short, but not warned with a 1500 ms cutoff.
        assertTrue(ScanAnimationGuard.isQuick(ScanAnimationGuard.boardGap(journal, Duration.ofMillis(1561))));
        assertFalse(ScanAnimationGuard.isQuick(ScanAnimationGuard.boardGap(journal, Duration.ofMillis(1975))));
    }

    @Test
    void eventsReadInOneGoUseJournalTimes() {
        assertEquals(Duration.ofSeconds(4),
                ScanAnimationGuard.boardGap(Duration.ofSeconds(4), Duration.ofMillis(3)));
        assertEquals(Duration.ofSeconds(8),
                ScanAnimationGuard.boardGap(Duration.ofSeconds(8), Duration.ofMillis(3)));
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

    static EliteLogEvent status(String time, boolean sampler) {
        return PARSER.parseRecord("{ \"timestamp\":\"" + time + "\", \"event\":\"Status\", \"Flags\":2097152,"
                + " \"Flags2\":17, \"SelectedWeapon\":\"" + (sampler ? "$humanoid_sampletool_name;" : "$humanoid_fists_name;")
                + "\" }");
    }

    /** 2026-12-24 Lysoosms FB-V c3-11 A 2: replay drawn 05:00:52, cut short again 05:00:58, finished next time. */
    @Test
    void replayCutShortBeforeAnalyse_warnsAgain() {
        ScanAnimationGuard guard = new ScanAnimationGuard();
        guard.onEvent(scan("2026-12-24T04:55:39Z", "Log", "Stratum", "Stratum Tectonicas", 4));
        guard.onEvent(scan("2026-12-24T04:56:31Z", "Sample", "Stratum", "Stratum Tectonicas", 4));
        guard.onEvent(scan("2026-12-24T04:57:58Z", "Sample", "Stratum", "Stratum Tectonicas", 4));
        assertTrue(guard.onEvent(embark("2026-12-24T04:58:01Z", 4)).isPresent());

        guard.onEvent(disembark("2026-12-24T04:58:13Z", 4));
        guard.onEvent(status("2026-12-24T05:00:44Z", false));
        guard.onEvent(status("2026-12-24T05:00:52Z", true));
        assertTrue(guard.onEvent(embark("2026-12-24T05:00:58Z", 4)).isPresent());
        assertFalse(guard.finishedDraw().isPresent());

        guard.onEvent(disembark("2026-12-24T05:01:05Z", 4));
        guard.onEvent(status("2026-12-24T05:01:10Z", true));
        guard.onEvent(scan("2026-12-24T05:01:16Z", "Analyse", "Stratum", "Stratum Tectonicas", 4));
        guard.onEvent(status("2026-12-24T05:01:22Z", false));
        assertFalse(guard.onEvent(embark("2026-12-24T05:01:26Z", 4)).isPresent());
        assertTrue(guard.finishedDraw().isPresent());
    }

    @Test
    void replayCutShortAfterAnalyse_warnsEveryTimeUntilItFinishes() {
        ScanAnimationGuard guard = new ScanAnimationGuard();
        guard.onEvent(status("2026-12-24T05:05:11Z", true));
        guard.onEvent(scan("2026-12-24T05:05:25Z", "Analyse", "Bacterium", "Bacterium Cerbrus", 4));
        assertTrue(guard.onEvent(embark("2026-12-24T05:05:26Z", 4)).isPresent());

        guard.onEvent(status("2026-12-24T05:06:00Z", true));
        assertTrue(guard.onEvent(embark("2026-12-24T05:06:05Z", 4)).isPresent());
        guard.onEvent(status("2026-12-24T05:07:00Z", true));
        // Put away just before boarding, as Elite reports it.
        guard.onEvent(status("2026-12-24T05:07:07Z", false));
        assertTrue(guard.onEvent(embark("2026-12-24T05:07:08Z", 4)).isPresent());
        guard.onEvent(status("2026-12-24T05:08:00Z", true));
        assertFalse(guard.onEvent(embark("2026-12-24T05:08:12Z", 4)).isPresent());
        guard.onEvent(status("2026-12-24T05:09:00Z", true));
        assertFalse(guard.onEvent(embark("2026-12-24T05:09:02Z", 4)).isPresent());
    }

    @Test
    void newScanProvesTheReplayFinished() {
        ScanAnimationGuard guard = new ScanAnimationGuard();
        guard.onEvent(scan("2026-12-24T05:05:25Z", "Analyse", "Bacterium", "Bacterium Cerbrus", 4));
        guard.onEvent(embark("2026-12-24T05:05:26Z", 4));
        guard.onEvent(status("2026-12-24T05:06:00Z", true));
        guard.onEvent(scan("2026-12-24T05:06:07Z", "Log", "Tussock", "Tussock Ignis", 4));

        assertTrue(guard.finishedDraw().isPresent());
        assertFalse(guard.onEvent(embark("2026-12-24T05:06:08Z", 4)).isPresent());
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
