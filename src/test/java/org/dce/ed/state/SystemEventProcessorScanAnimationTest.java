package org.dce.ed.state;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.HashSet;

import org.dce.ed.exobiology.BioScannerDrawn;
import org.dce.ed.logreader.EliteLogEvent;
import org.dce.ed.logreader.EliteLogParser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Replays the 2026-12-17 Byeia Thaa UD-K d8-53 BC 1 d session where the commander boarded 1s after Analyse. */
class SystemEventProcessorScanAnimationTest {

    private static final EliteLogParser PARSER = new EliteLogParser();
    private static final long ADDR = 1831174408907L;
    private static final int BODY = 37;

    private SystemState state;
    private SystemEventProcessor proc;
    private BodyInfo body;

    @BeforeEach
    void setUp() {
        BioScannerDrawn.resetForTests();
        state = new SystemState();
        state.setSystemName("Byeia Thaa UD-K d8-53");
        state.setSystemAddress(ADDR);
        body = state.getOrCreateBody(BODY);
        body.setBodyId(BODY);
        body.setBodyName("Byeia Thaa UD-K d8-53 BC 1 d");
        body.setBodyShortName("BC 1 d");
        proc = new SystemEventProcessor("test", state);
    }

    private void feed(String json) {
        EliteLogEvent e = PARSER.parseRecord(json);
        proc.handleEvent(e);
    }

    private void scan(String time, String type, String genus, String species) {
        feed("{ \"timestamp\":\"" + time + "\", \"event\":\"ScanOrganic\", \"ScanType\":\"" + type
                + "\", \"Genus_Localised\":\"" + genus + "\", \"Species_Localised\":\"" + species
                + "\", \"SystemAddress\":" + ADDR + ", \"Body\":" + BODY + " }");
    }

    private void embark(String time) {
        feed("{ \"timestamp\":\"" + time + "\", \"event\":\"Embark\", \"SRV\":true, \"SystemAddress\":" + ADDR
                + ", \"BodyID\":" + BODY + ", \"OnPlanet\":true }");
    }

    private void disembark(String time) {
        feed("{ \"timestamp\":\"" + time + "\", \"event\":\"Disembark\", \"SRV\":true, \"SystemAddress\":" + ADDR
                + ", \"BodyID\":" + BODY + ", \"OnPlanet\":true }");
    }

    private void status(String time, int flags2, String weapon) {
        feed("{ \"timestamp\":\"" + time + "\", \"event\":\"Status\", \"Flags\":2097152, \"Flags2\":" + flags2
                + ", \"SelectedWeapon\":\"" + weapon + "\", \"BodyName\":\"Byeia Thaa UD-K d8-53 BC 1 d\" }");
    }

    /** Flags2 OnFoot | OnFootOnPlanet. */
    private static final int ON_FOOT = 1 | 16;

    @Test
    void quickBoardStaysUnconfirmedUntilSamplerDrawnOnFoot() {
        // Tubus: normal 5s wait before boarding.
        scan("2026-12-17T02:41:18Z", "Sample", "Tubus", "Tubus Compagibus");
        scan("2026-12-17T02:41:23Z", "Analyse", "Tubus", "Tubus Compagibus");
        embark("2026-12-17T02:41:28Z");
        // Bacterium: holding the sampler, third sample, boarded 1s after Analyse.
        disembark("2026-12-17T02:44:10Z");
        status("2026-12-17T02:44:20Z", ON_FOOT, "$humanoid_sampletool_name;");
        scan("2026-12-17T02:44:27Z", "Sample", "Bacterium", "Bacterium Aurasus");
        scan("2026-12-17T02:44:32Z", "Analyse", "Bacterium", "Bacterium Aurasus");
        status("2026-12-17T02:44:33Z", ON_FOOT, "$humanoid_sampletool_name;");
        embark("2026-12-17T02:44:33Z");

        assertTrue(body.isBioSpeciesAnalysed("Bacterium Aurasus"), "journal completion is never dropped");
        assertTrue(body.isBioCompletionUnconfirmed("Bacterium Aurasus"));
        assertTrue(body.isBioSpeciesAnalysed("Tubus Compagibus"));
        assertFalse(body.isBioCompletionUnconfirmed("Tubus Compagibus"));

        // Got out again but did not draw the sampler: still unconfirmed.
        disembark("2026-12-17T03:44:37Z");
        status("2026-12-17T03:44:38Z", ON_FOOT, "$humanoid_fists_name;");
        assertTrue(body.isBioCompletionUnconfirmed("Bacterium Aurasus"));

        // Sampler drawn, but boarded again before the replayed animation finished: still unconfirmed.
        status("2026-12-17T03:44:50Z", ON_FOOT, "$humanoid_sampletool_name;");
        assertTrue(body.isBioCompletionUnconfirmed("Bacterium Aurasus"));
        embark("2026-12-17T03:44:56Z");
        status("2026-12-17T03:45:20Z", 0, "");
        assertTrue(body.isBioCompletionUnconfirmed("Bacterium Aurasus"));

        // Drawn again and kept out until it finished: resolved.
        disembark("2026-12-17T03:46:00Z");
        status("2026-12-17T03:46:10Z", ON_FOOT, "$humanoid_sampletool_name;");
        status("2026-12-17T03:46:21Z", ON_FOOT, "$humanoid_sampletool_name;");
        assertTrue(body.isBioCompletionUnconfirmed("Bacterium Aurasus"));
        status("2026-12-17T03:46:22Z", ON_FOOT, "$humanoid_sampletool_name;");
        assertFalse(body.isBioCompletionUnconfirmed("Bacterium Aurasus"));
        assertTrue(body.isBioSpeciesAnalysed("Bacterium Aurasus"));
        assertTrue(body.getUnconfirmedBioCompletions() == null, "resolved flag is pruned from the body");
    }

    @Test
    void samplerSelectedInSrvDoesNotCount() {
        scan("2026-12-17T02:44:32Z", "Analyse", "Bacterium", "Bacterium Aurasus");
        embark("2026-12-17T02:44:33Z");

        status("2026-12-17T02:44:40Z", 0, "$humanoid_sampletool_name;");

        assertTrue(body.isBioCompletionUnconfirmed("Bacterium Aurasus"));
    }

    @Test
    void unconfirmedSurvivesRestartAndClearsFromDrawElsewhere() {
        scan("2026-12-17T02:44:32Z", "Analyse", "Bacterium", "Bacterium Aurasus");
        embark("2026-12-17T02:44:33Z");

        // Restart: a fresh BodyInfo restored from the cached map (as SystemCache does).
        BodyInfo restored = new SystemState().getOrCreateBody(BODY);
        restored.setAnalysedBioDisplayNames(new HashSet<>(body.getAnalysedBioDisplayNames()));
        restored.setUnconfirmedBioCompletions(new HashMap<>(body.getUnconfirmedBioCompletions()));
        assertTrue(restored.isBioSpeciesAnalysed("Bacterium Aurasus"));
        assertTrue(restored.isBioCompletionUnconfirmed("Bacterium Aurasus"));

        // Sampler drawn on another body (or in another system): the restored flag resolves too.
        SystemState other = new SystemState();
        other.setSystemAddress(99L);
        SystemEventProcessor otherProc = new SystemEventProcessor("test", other);
        for (String time : new String[] { "2026-12-17T05:00:00Z", "2026-12-17T05:00:12Z" }) {
            otherProc.handleEvent(PARSER.parseRecord(
                    "{ \"timestamp\":\"" + time + "\", \"event\":\"Status\", \"Flags\":2097152,"
                            + " \"Flags2\":17, \"SelectedWeapon\":\"$humanoid_sampletool_name;\" }"));
        }

        assertFalse(restored.isBioCompletionUnconfirmed("Bacterium Aurasus"));
        assertFalse(body.isBioCompletionUnconfirmed("Bacterium Aurasus"));
    }
}
