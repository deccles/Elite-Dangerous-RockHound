package org.dce.ed.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Rectangle;

import org.junit.jupiter.api.Test;

class EliteControlSenderTest {

    private static final Rectangle GAME = new Rectangle(100, 0, 3440, 1440);

    @Test
    void mousePressesGoToTheMiddleOfTheGame() {
        var p = EliteControlSender.freePoint(GAME, (x, y) -> true);
        assertEquals(1820, p.x);
        assertEquals(720, p.y);
    }

    @Test
    void mousePressesAvoidWindowsOverTheGame() {
        Rectangle overlay = new Rectangle(1200, 0, 1200, 1440);
        var p = EliteControlSender.freePoint(GAME, (x, y) -> !overlay.contains(x, y));
        assertTrue(GAME.contains(p.x, p.y));
        assertTrue(!overlay.contains(p.x, p.y));
    }

    @Test
    void nothingIsPressedWhenTheGameIsCovered() {
        assertNull(EliteControlSender.freePoint(GAME, (x, y) -> false));
    }
}
