package org.dce.ed.state;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.dce.ed.cache.SystemCache;
import org.dce.ed.exobiology.OrganicDataLedger.Sample;
import org.dce.ed.logreader.EliteLogParser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SystemEventProcessorDeathTest {

    private static final EliteLogParser PARSER = new EliteLogParser();
    private static final long ADDR = 910010L;
    private SystemState state;
    private SystemEventProcessor proc;
    private BodyInfo body;

    @BeforeEach
    void setUp() {
        state = new SystemState();
        state.setSystemName("Death Test");
        state.setSystemAddress(ADDR);
        body = state.getOrCreateBody(5);
        body.setBodyId(5);
        body.setBodyName("Death Test 5");
        proc = new SystemEventProcessor("test", state);
        proc.setHeldFromJournalsForTests(before -> List.of());
    }

    private void scan(String species) {
        proc.handleEvent(PARSER.parseRecord("{ \"timestamp\":\"2026-12-25T04:20:00Z\", \"event\":\"ScanOrganic\", "
                + "\"ScanType\":\"Analyse\", \"Genus_Localised\":\"" + species.split(" ")[0]
                + "\", \"Species_Localised\":\"" + species + "\", \"SystemAddress\":" + ADDR + ", \"Body\":5 }"));
    }

    private void event(String name) {
        proc.handleEvent(PARSER.parseRecord("{ \"timestamp\":\"2026-12-25T04:54:25Z\", \"event\":\"" + name + "\" }"));
    }

    @Test
    void deathUnticksUnsoldButNotSoldAndSurvivesSave() {
        scan("Osseus Fractus");
        event("SellOrganicData");
        scan("Stratum Tectonicas");
        SystemCache.getInstance().storeSystem(state);
        event("Died");
        SystemCache.getInstance().storeSystem(state);

        assertEquals(0, body.getBioSampleCount("Stratum Tectonicas"));
        assertFalse(body.isBioSpeciesAnalysed("Stratum Tectonicas"));
        assertEquals(3, body.getBioSampleCount("Osseus Fractus"));
        assertEquals(java.util.Set.of("Osseus Fractus"), SystemCache.getInstance().get(ADDR, null)
                .bodies.get(0).bioSampleCountsByDisplayName.keySet());
    }

    @Test
    void samplesFromBeforeTheOverlayStartedAreLostToo() {
        body.recordBioSample("Stratum Tectonicas", "Analyse");
        proc.setHeldFromJournalsForTests(before -> List.of(new Sample(ADDR, 5, "Stratum Tectonicas", true)));
        event("Died");
        assertEquals(0, body.getBioSampleCount("Stratum Tectonicas"));

        scan("Stratum Tectonicas");
        assertTrue(body.isBioSpeciesAnalysed("Stratum Tectonicas"), "can be scanned again");
        event("Resurrect");
        assertEquals(3, body.getBioSampleCount("Stratum Tectonicas"));
    }
}
