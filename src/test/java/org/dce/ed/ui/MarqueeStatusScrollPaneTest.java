package org.dce.ed.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.GraphicsEnvironment;

import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

class MarqueeStatusScrollPaneTest {

    /** The longest failure message shows its end well before it is cleared (35 seconds). */
    @Test
    void aLongMessage_waitsAtItsStart_thenPassesWholeInTime() throws Exception {
        Assumptions.assumeFalse(GraphicsEnvironment.isHeadless());
        SwingUtilities.invokeAndWait(() -> {
            JLabel label = new JLabel("");
            MarqueeStatusScrollPane pane = new MarqueeStatusScrollPane(label);
            JFrame frame = new JFrame();
            try {
                frame.setUndecorated(true);
                frame.add(pane);
                frame.pack(); // displayable, never shown
                frame.setSize(300, 32);
                label.setText("Failed: " + "Refuel carrier: not known. ".repeat(9).substring(0, 232));
                frame.validate();
                pane.sync();
                frame.validate();
                int end = label.getPreferredSize().width - pane.getViewport().getWidth();
                assertTrue(end > 0, "scrolls");

                for (int i = 0; i < MarqueeStatusScrollPane.PAUSE_TICKS; i++) {
                    pane.tick();
                }
                assertEquals(0, pane.getViewport().getViewPosition().x, "still at the start");
                int ticks = MarqueeStatusScrollPane.PAUSE_TICKS;
                while (pane.getViewport().getViewPosition().x < end) {
                    pane.tick();
                    assertTrue(++ticks * MarqueeStatusScrollPane.TIMER_MS < 30_000, "too slow to read the end");
                }
            } finally {
                frame.dispose();
            }
        });
    }
}
