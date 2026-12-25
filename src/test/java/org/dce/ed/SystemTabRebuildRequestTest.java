package org.dce.ed;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Component;
import java.awt.Container;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.swing.JTable;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;

class SystemTabRebuildRequestTest {

    /** Scans arrive on the journal thread, so one can land while the table is still being rebuilt for the last one. */
    @Test
    void requestMadeDuringARebuildGetsItsOwnRebuild() throws Exception {
        AtomicBoolean requested = new AtomicBoolean();
        AtomicBoolean firstRebuildOver = new AtomicBoolean();
        AtomicBoolean rebuiltAgain = new AtomicBoolean();
        SwingUtilities.invokeAndWait(() -> {
            SystemTabPanel panel = new SystemTabPanel();
            JTable table = findTable(panel);
            table.getModel().addTableModelListener(e -> {
                if (requested.compareAndSet(false, true)) {
                    SwingUtilities.invokeLater(() -> firstRebuildOver.set(true));
                    panel.refreshFromSavedOverlayPreferences();
                } else if (firstRebuildOver.get()) {
                    rebuiltAgain.set(true);
                }
            });
            panel.refreshFromSavedOverlayPreferences();
        });
        for (int i = 0; i < 6; i++) {
            SwingUtilities.invokeAndWait(() -> { });
        }
        assertTrue(requested.get(), "first rebuild ran");
        assertTrue(rebuiltAgain.get(), "the request made during it was not dropped");
    }

    private static JTable findTable(Component component) {
        if (component instanceof JTable table) {
            return table;
        }
        if (component instanceof Container container) {
            for (Component child : container.getComponents()) {
                JTable match = findTable(child);
                if (match != null) {
                    return match;
                }
            }
        }
        return null;
    }
}
