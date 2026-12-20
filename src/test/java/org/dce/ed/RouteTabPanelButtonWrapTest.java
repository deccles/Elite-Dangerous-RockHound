package org.dce.ed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Component;
import java.awt.Container;
import java.awt.Dimension;
import java.util.ArrayList;
import java.util.List;

import javax.swing.JButton;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;

/** Script buttons that do not fit beside the others go on another row, in full view. */
class RouteTabPanelButtonWrapTest {

    @Test
    void buttonsThatDoNotFit_wrapInFullView_andReturnWhenWidened() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            FleetCarrierTabPanel fleet = new FleetCarrierTabPanel(() -> false);
            List<JButton> buttons = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                JButton b = new JButton("B" + i);
                b.setPreferredSize(new Dimension(150, 40));
                buttons.add(b);
                fleet.addCopyStripComponentLeft(b);
            }
            Container strip = buttons.get(0).getParent();

            layout(fleet, 575);
            int twoRows = strip.getHeight();
            // Never wider than the window the user set, nor asking to be.
            assertEquals(575, strip.getWidth());
            assertTrue(strip.getPreferredSize().width <= 575);
            assertInView(strip, buttons);
            assertEquals(2, buttons.stream().mapToInt(Component::getY).distinct().count());

            layout(fleet, 1200);
            assertInView(strip, buttons);
            assertEquals(1, buttons.stream().mapToInt(Component::getY).distinct().count());
            assertTrue(strip.getHeight() < twoRows);

            layout(fleet, 575);
            assertEquals(twoRows, strip.getHeight());
            assertInView(strip, buttons);
            // Right-justified: the first row ends at the strip's right padding.
            int right = buttons.stream().mapToInt(b -> b.getX() + b.getWidth()).max().orElse(0);
            assertEquals(strip.getWidth() - strip.getInsets().right, right);
        });
    }

    private static void assertInView(Container strip, List<JButton> buttons) {
        Container parent = strip.getParent();
        assertTrue(strip.getY() + strip.getHeight() <= parent.getHeight());
        for (JButton b : buttons) {
            assertTrue(b.getX() >= 0 && b.getY() >= 0 && b.getX() + b.getWidth() <= strip.getWidth()
                    && b.getY() + b.getHeight() <= strip.getHeight(), b.getText() + " " + b.getBounds());
        }
    }

    private static void layout(Container c, int width) {
        c.setSize(width, 1400);
        layoutTree(c);
    }

    private static void layoutTree(Container c) {
        c.doLayout();
        for (Component child : c.getComponents()) {
            if (child instanceof Container k) {
                layoutTree(k);
            }
        }
    }
}
