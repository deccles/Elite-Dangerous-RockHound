package org.dce.ed.exobiology;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.dce.ed.cache.CachedBody;
import org.dce.ed.cache.SystemCache;
import org.dce.ed.logreader.EliteLogEvent;
import org.dce.ed.logreader.EliteLogParser;
import org.dce.ed.logreader.JournalSystemRescanFilter;
import org.dce.ed.session.EdoSessionState;
import org.dce.ed.state.BodyInfo;
import org.dce.ed.state.SystemState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A death loses unsold samples; from the 2026-12-25 Nomad crash at Lysoosms ZO-Y c1-3. */
class OrganicDataLossTest {

    private static final EliteLogParser PARSER = new EliteLogParser();
    private static final String STRATUM = "Stratum Tectonicas";
    private static final String OSSEUS = "Osseus Fractus";

    private static String scan(String time, long system, int body, String type, String name) {
        return "{ \"timestamp\":\"" + time + "\", \"event\":\"ScanOrganic\", \"ScanType\":\"" + type
                + "\", \"Genus_Localised\":\"" + name.split(" ")[0] + "\", \"Species_Localised\":\"" + name
                + "\", \"SystemAddress\":" + system + ", \"Body\":" + body + " }";
    }

    private static String event(String time, String name) {
        return "{ \"timestamp\":\"" + time + "\", \"event\":\"" + name + "\" }";
    }

    private static OrganicDataLedger ledger(String... lines) {
        OrganicDataLedger l = new OrganicDataLedger();
        for (String s : lines) {
            l.onEvent(PARSER.parseRecord(s));
        }
        return l;
    }

    @Test
    void deathLosesOnlyWhatWasUnsold() {
        OrganicDataLedger l = ledger(
                scan("2026-12-24T01:00:00Z", 1, 4, "Analyse", STRATUM),
                event("2026-12-24T02:00:00Z", "SellOrganicData"),
                scan("2026-12-24T03:00:00Z", 1, 5, "Analyse", OSSEUS),
                scan("2026-12-24T03:10:00Z", 2, 5, "Log", STRATUM),
                event("2026-12-24T04:00:00Z", "Died"),
                event("2026-12-24T04:01:00Z", "Died"));
        assertEquals(List.of(new OrganicDataLedger.Sample(1, 5, OSSEUS, true),
                new OrganicDataLedger.Sample(2, 5, STRATUM, false)), l.lost());
        assertTrue(l.held().isEmpty());
    }

    @Test
    void resurrectWithoutDeathKeepsSamplesAndRescanRecoversThem() {
        assertEquals(1, ledger(scan("2026-08-31T01:00:00Z", 1, 4, "Analyse", STRATUM),
                event("2026-09-03T02:00:00Z", "Resurrect")).held().size());
        OrganicDataLedger l = ledger(scan("2026-12-24T01:00:00Z", 1, 4, "Analyse", STRATUM),
                event("2026-12-24T02:00:00Z", "Died"),
                scan("2026-12-24T03:00:00Z", 1, 4, "Analyse", STRATUM));
        assertTrue(l.lost().isEmpty());
        assertEquals(1, l.held().size());
    }

    @Test
    void journalLookbackCrossesFilesAndStopsAtTheDeath(@TempDir Path dir) throws Exception {
        Files.write(dir.resolve("Journal.2026-12-23T000000.01.log"), List.of(
                event("2026-12-23T01:00:00Z", "SellOrganicData"),
                scan("2026-12-23T02:00:00Z", 1, 4, "Analyse", STRATUM)));
        Files.write(dir.resolve("Journal.2026-12-24T000000.01.log"), List.of(
                scan("2026-12-24T01:00:00Z", 1, 5, "Analyse", OSSEUS),
                event("2026-12-24T02:00:00Z", "Died"),
                scan("2026-12-24T03:00:00Z", 1, 6, "Analyse", OSSEUS)));
        assertEquals(2, OrganicDataLedger.fromJournals(dir, Instant.parse("2026-12-24T02:00:00Z")).held().size());
        assertEquals(1, OrganicDataLedger.fromJournals(dir, null).held().size());
    }

    @Test
    void singleSystemRescanKeepsDeathsButNeedsSystemEvents() {
        List<EliteLogEvent> events = List.of(
                PARSER.parseRecord(scan("2026-12-24T01:00:00Z", 1, 4, "Analyse", STRATUM)),
                PARSER.parseRecord(event("2026-12-24T02:00:00Z", "Died")));
        assertEquals(2, JournalSystemRescanFilter.filterForSystemRescan(events, "A", 1).size());
        assertTrue(JournalSystemRescanFilter.filterForSystemRescan(events, "B", 2).isEmpty());
    }

    private static void store(long system, String name, String... done) {
        SystemState s = new SystemState();
        s.setSystemName(name);
        s.setSystemAddress(system);
        BodyInfo b = s.getOrCreateBody(5);
        b.setBodyId(5);
        b.setBodyName(name + " 5");
        b.setWasMapped(Boolean.FALSE);
        for (String d : done) {
            b.recordBioSamplePoint(d, "Log", 1, 2);
            b.recordBioSample(d, "Analyse");
        }
        SystemCache.getInstance().storeSystem(s);
    }

    private static CachedBody cached(long system) {
        return SystemCache.getInstance().get(system, null).bodies.get(0);
    }

    @Test
    void cacheForgetsLostSpeciesAndKeepsTheRest() {
        store(910001L, "Loss Test A", STRATUM, OSSEUS);
        SystemCache cache = SystemCache.getInstance();
        assertTrue(cache.forgetBioSamples(910001L, Map.of(5, List.of(STRATUM))));
        assertFalse(cache.forgetBioSamples(910001L, Map.of(5, List.of(STRATUM))), "second pass changes nothing");
        CachedBody b = cached(910001L);
        assertEquals(java.util.Set.of(OSSEUS), b.bioSampleCountsByDisplayName.keySet());
        assertFalse(b.analysedBioDisplayNames.contains(STRATUM));
        assertTrue(b.observedBioDisplayNames.contains(STRATUM), "species stays known on the body");
        assertEquals(1, b.abandonedBioSamplePointsByDisplayName.get(STRATUM).size(), "pins kept as parked");
    }

    @Test
    void startupCatchUpRestoresTheCountOfASpeciesBeingSampledAgain(@TempDir Path dir) throws Exception {
        store(910004L, "Loss Test D", STRATUM);
        Files.write(dir.resolve("Journal.2026-12-25T000000.01.log"), List.of(
                scan("2026-12-25T04:35:27Z", 910004L, 5, "Analyse", STRATUM),
                event("2026-12-25T04:54:25Z", "Died"),
                scan("2026-12-25T05:15:37Z", 910004L, 5, "Log", STRATUM),
                scan("2026-12-25T05:17:11Z", 910004L, 5, "Sample", STRATUM)));
        OrganicDataCatchUp.run(dir, Instant.parse("2026-12-25T05:18:00Z"));
        CachedBody b = cached(910004L);
        assertEquals(2, b.bioSampleCountsByDisplayName.get(STRATUM));
        assertFalse(b.analysedBioDisplayNames.contains(STRATUM));

        SystemState loaded = new SystemState();
        SystemCache.getInstance().loadInto(loaded, SystemCache.getInstance().get(910004L, null));
        BodyInfo body = loaded.getBodies().get(5);
        assertEquals(2, body.getBioSampleCount(STRATUM), "survives loading into the overlay");
        body.recordBioSample(STRATUM, "Sample");
        body.recordBioSample(STRATUM, "Analyse");
        assertTrue(body.isBioSpeciesAnalysed(STRATUM));
    }

    @Test
    void startupCatchUpUnticksAndRecomputesTotalOnce(@TempDir Path dir) throws Exception {
        store(910002L, "Loss Test B", STRATUM);
        store(910003L, "Loss Test C", OSSEUS);
        SystemCache cache = SystemCache.getInstance();
        EdoSessionState session = cache.loadEdoSessionState();
        session.setExobiologyCreditsTotalUnsold(227_000_000L);
        cache.saveEdoSessionState(session);
        Files.write(dir.resolve("Journal.2026-12-24T000000.01.log"), List.of(
                scan("2026-12-24T01:00:00Z", 910002L, 5, "Analyse", STRATUM),
                event("2026-12-24T02:00:00Z", "Died"),
                scan("2026-12-24T03:00:00Z", 910003L, 5, "Analyse", OSSEUS)));

        OrganicDataCatchUp.run(dir, Instant.parse("2026-12-24T04:00:00Z"));
        assertNull(cached(910002L).bioSampleCountsByDisplayName.get(STRATUM));
        assertEquals(3, cached(910003L).bioSampleCountsByDisplayName.get(OSSEUS));
        long expected = ExobiologyData.estimatePayout("Osseus", "Fractus", true);
        assertEquals(expected, cache.getPersistedExobiologyCreditsTotalUnsold());

        session = cache.loadEdoSessionState();
        session.setExobiologyCreditsTotalUnsold(5L);
        cache.saveEdoSessionState(session);
        OrganicDataCatchUp.run(dir, Instant.parse("2026-12-24T04:00:00Z"));
        assertEquals(5L, cache.getPersistedExobiologyCreditsTotalUnsold(), "agreeing state is left alone");
    }
}
