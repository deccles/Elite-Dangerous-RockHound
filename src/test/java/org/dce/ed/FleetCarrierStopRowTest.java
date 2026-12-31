package org.dce.ed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Component;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

import javax.imageio.ImageIO;
import javax.swing.JButton;
import javax.swing.SwingUtilities;

import org.dce.ed.logreader.OwnedFleetCarrierTracker;
import org.dce.ed.route.RouteEntry;
import org.dce.ed.route.RouteScanStatus;
import org.junit.jupiter.api.Test;

/** The options button on the selected stop of the carrier's route. */
class FleetCarrierStopRowTest {

    private static JButton options(FleetCarrierTabPanel p) {
        for (Component c : p.table.getComponents()) {
            if (c instanceof JButton b) {
                return b;
            }
        }
        throw new AssertionError("no button");
    }

    @Test
    void theButton_isOnTheSelectedStop_andStaysAfterARebuild() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            FleetCarrierTabPanel p = new FleetCarrierTabPanel(() -> false, new OwnedFleetCarrierTracker());
            List<RouteEntry> rows = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                rows.add(new RouteEntry(i, "Lysoosms KH-T c4-" + i, 9_000_000_001L + i, "K", 400,
                        RouteScanStatus.UNKNOWN));
            }
            rows.get(1).stopBody = rows.get(1).systemName + " 2 a";
            rows.get(1).stopHold = true;
            rows.get(2).stopHold = true;
            p.routeSessionForTests().replaceBaseRouteEntries(rows);
            p.routeSessionForTests().applyKnownCurrentSystem(rows.get(1).systemName, rows.get(1).systemAddress, null);
            p.rebuildDisplayedEntries();
            p.setSize(560, 300);
            layout(p);
            JButton b = options(p);
            assertFalse(b.isVisible());

            p.table.setRowSelectionInterval(0, 0);
            assertFalse(b.isVisible(), "passed already");
            p.table.setRowSelectionInterval(2, 2);
            assertTrue(b.isVisible());
            assertEquals(2, p.table.rowAtPoint(b.getLocation()));
            assertTrue(b.getText() == null || b.getText().isEmpty(), "no room for a label");
            p.table.getColumnModel().getColumn(p.table.columnAtPoint(b.getLocation())).setWidth(290);
            p.rebuildDisplayedEntries();
            assertEquals("Planet", b.getText());
            assertTrue(b.getWidth() >= b.getPreferredSize().width, "its whole label shows");
            BufferedImage drawn = new BufferedImage(b.getWidth(), b.getHeight(), BufferedImage.TYPE_INT_RGB);
            b.paint(drawn.getGraphics());
            assertEquals(org.dce.ed.ui.EdoUi.User.MAIN_TEXT.getRGB(), drawn.getRGB(2, 2), "stands out on the row");
            String pictures = System.getProperty("edo.test.pictures");
            if (pictures != null) {
                p.routeSessionForTests().getBaseRouteEntries().get(2).stopBody = rows.get(2).systemName + " 4 a";
                p.rebuildDisplayedEntries();
                BufferedImage image = new BufferedImage(560, 300, BufferedImage.TYPE_INT_RGB);
                Graphics2D g = image.createGraphics();
                p.paint(g);
                g.dispose();
                try {
                    ImageIO.write(image, "png", new File(pictures, "stop-row.png"));
                } catch (java.io.IOException ex) {
                    throw new java.io.UncheckedIOException(ex);
                }
            }
            p.table.setRowSelectionInterval(1, 1);
            assertEquals("Hold", b.getText(), "the carrier is here");
            p.table.setRowSelectionInterval(2, 2);
            p.rebuildDisplayedEntries();
            assertEquals(2, p.table.getSelectedRow());
            assertTrue(b.isVisible());
        });
    }

    private static void layout(java.awt.Container c) {
        c.doLayout();
        for (Component x : c.getComponents()) {
            if (x instanceof java.awt.Container k) {
                layout(k);
            }
        }
    }

    @Test
    void whereThereIsNoRoom_theSystemIsCut_notTheBody() {
        RouteEntry e = new RouteEntry();
        e.systemName = "Lysoosms KH-T c4-3";
        e.stopBody = "Lysoosms KH-T c4-3 2 a";
        java.awt.FontMetrics fm = new java.awt.Canvas().getFontMetrics(new java.awt.Font("Monospaced", 0, 12));
        assertEquals("Lysoosms KH-T c4-3 > 2 a", RouteTabPanel.stopText(e, fm, 1000));
        String cut = RouteTabPanel.stopText(e, fm, fm.stringWidth("Lysoosms KH-T c4"));
        assertTrue(cut.startsWith("Lys") && cut.endsWith("... > 2 a"), cut);
    }
}
