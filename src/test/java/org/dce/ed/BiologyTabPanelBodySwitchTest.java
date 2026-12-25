package org.dce.ed;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Component;
import java.awt.Container;

import javax.swing.JTable;
import javax.swing.SwingUtilities;

import org.dce.ed.logreader.EliteLogParser;
import org.dce.ed.state.BodyInfo;
import org.dce.ed.state.SystemState;
import org.junit.jupiter.api.Test;

/** 2026-12-25: finished a scan on A 6, flew to A 3, and the tab kept showing A 6 until touchdown. */
class BiologyTabPanelBodySwitchTest {

    private static final String SYSTEM = "Lysoosms ZO-Y c1-3";
    private static final EliteLogParser PARSER = new EliteLogParser();

    @Test
    void approachingAnotherPlanetShowsItsSpeciesBeforeLanding() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            SystemTabPanel system = new SystemTabPanel();
            SystemState state = system.getState();
            state.resetBodies();
            state.setSystemName(SYSTEM);
            state.setSystemAddress(910020L);
            addBody(state, 10, "A 6", "Bacterium Informem");
            addBody(state, 5, "A 3", "Osseus Fractus");
            BiologyTabPanel bio = new BiologyTabPanel();
            bio.setSystemTabPanel(system);

            status(bio, "A 6");
            bio.handleLogEvent(PARSER.parseRecord("{ \"timestamp\":\"2026-12-25T05:04:07Z\", "
                    + "\"event\":\"ScanOrganic\", \"ScanType\":\"Analyse\", \"Genus_Localised\":\"Bacterium\", "
                    + "\"Species_Localised\":\"Bacterium Informem\", \"SystemAddress\":910020, \"Body\":10 }"));
            assertTrue(tableText(bio).contains("Informem"), tableText(bio));

            status(bio, "A 3");
            assertTrue(tableText(bio).contains("Fractus"), tableText(bio));
            assertFalse(tableText(bio).contains("Informem"), tableText(bio));

            status(bio, "A 6");
            assertTrue(tableText(bio).contains("Informem"), tableText(bio));
        });
    }

    private static void addBody(SystemState state, int id, String shortName, String species) {
        BodyInfo b = state.getOrCreateBody(id);
        b.setBodyId(id);
        b.setBodyName(SYSTEM + " " + shortName);
        b.setHasBio(true);
        b.addObservedGenusPrefix(species.split(" ")[0]);
        b.recordBioSample(species, "Analyse");
    }

    private static void status(BiologyTabPanel bio, String shortName) {
        bio.handleLogEvent(PARSER.parseRecord("{ \"timestamp\":\"2026-12-25T05:12:50Z\", \"event\":\"Status\", "
                + "\"Flags\":2097152, \"Flags2\":0, \"Latitude\":26.9, \"Longitude\":66.1, \"Heading\":62, "
                + "\"Altitude\":5000, \"BodyName\":\"" + SYSTEM + " " + shortName
                + "\", \"PlanetRadius\":1673017.25 }"));
    }

    private static String tableText(Container root) {
        StringBuilder sb = new StringBuilder();
        for (Component c : root.getComponents()) {
            if (c instanceof JTable t) {
                for (int r = 0; r < t.getRowCount(); r++) {
                    for (int col = 0; col < t.getColumnCount(); col++) {
                        sb.append(t.getValueAt(r, col)).append(' ');
                    }
                }
            } else if (c instanceof Container k) {
                sb.append(tableText(k));
            }
        }
        return sb.toString();
    }
}
