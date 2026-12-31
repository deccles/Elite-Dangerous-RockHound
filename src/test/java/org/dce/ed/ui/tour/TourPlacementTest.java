package org.dce.ed.ui.tour;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Dimension;
import java.awt.Point;
import java.awt.Rectangle;
import java.util.List;

import org.junit.jupiter.api.Test;

class TourPlacementTest {

    private static final Rectangle SCREEN = new Rectangle(0, 0, 1920, 1080);
    private static final Dimension CARD = new Dimension(440, 280);

    private static Rectangle place(Rectangle host, Rectangle clear) {
        Point p = TourPlacement.place(host, SCREEN, CARD, List.of(clear));
        return new Rectangle(p, CARD);
    }

    @Test
    void besideTheWindowOnTheSideWithRoom() {
        assertTrue(place(new Rectangle(100, 50, 600, 900), new Rectangle(100, 90, 600, 30)).x >= 700);
        assertTrue(place(new Rectangle(1300, 50, 600, 900), new Rectangle(1300, 90, 600, 30)).getMaxX() <= 1300);
    }

    @Test
    void overAFullScreenWindowItLeavesThePartFree() {
        Rectangle top = new Rectangle(0, 90, 1920, 30);
        assertTrue(place(SCREEN, top).y >= 120);
        Rectangle bottom = new Rectangle(0, 1000, 1920, 30);
        assertTrue(place(SCREEN, bottom).getMaxY() <= 1000);
    }

    @Test
    void windowPartlyOffTheScreenKeepsTheCardOnIt() {
        Rectangle card = place(new Rectangle(1700, 900, 600, 900), new Rectangle(1700, 940, 600, 30));
        assertTrue(SCREEN.contains(card), card.toString());
    }

    @Test
    void partInAnotherWindowIsNotCovered() {
        Rectangle floating = new Rectangle(720, 60, 300, 30);
        assertFalse(place(new Rectangle(100, 50, 600, 900), floating).intersects(floating));
    }

    @Test
    void framesThatTouchBecomeOne() {
        javax.swing.JLayeredPane a = new javax.swing.JLayeredPane();
        javax.swing.JLayeredPane b = new javax.swing.JLayeredPane();
        var merged = TourHighlight.merge(List.of(
                new TourHighlight.Place(a, new Rectangle(0, 0, 10, 10)),
                new TourHighlight.Place(a, new Rectangle(16, 0, 10, 10)),
                new TourHighlight.Place(b, new Rectangle(8, 0, 10, 10)),
                new TourHighlight.Place(a, new Rectangle(8, 0, 10, 10)),
                new TourHighlight.Place(a, new Rectangle(50, 0, 10, 10))));
        assertEquals(3, merged.size());
        assertTrue(merged.contains(new TourHighlight.Place(a, new Rectangle(0, 0, 26, 10))));
    }
}
