package org.dce.ed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.dce.ed.SurfaceMotion.Pose;
import org.junit.jupiter.api.Test;

class SurfaceMotionTest {

    private static final double R = 500_000;
    private static final double M = Math.toDegrees(1 / R);
    private final SurfaceMotion motion = new SurfaceMotion();

    private void fix(double t, double northM, double heading) {
        motion.update(t, northM * M, 10, heading, heading, true, R);
    }

    @Test
    void steadyFlightMovesEvenlyBetweenAndAcrossUpdates() {
        for (int i = 0; i < 5; i++) {
            fix(i, i * 50, 0);
        }
        for (double t = 4; t <= 5; t += 0.1) {
            assertEquals(t * 50, motion.at(t).lat() / M, 0.01);
        }
        Pose before = motion.at(5.03);
        fix(5.03, 250, 0);
        assertEquals(before.lat() / M, motion.at(5.03).lat() / M, 0.01);
    }

    @Test
    void anUpdateCorrectsTheEstimateWithoutAJump() {
        fix(0, 0, 0);
        fix(1, 50, 0);
        fix(2, 100, 0);
        Pose shown = motion.at(3);
        fix(3, 110, 0);
        assertEquals(0, motion.metresBetween(shown, motion.at(3)), 0.01);
        assertEquals(110, motion.at(8).lat() / M, 0.01);
    }

    @Test
    void withNoMoreUpdatesItRestsOnTheLastRealPosition() {
        fix(0, 0, 0);
        fix(1, 50, 0);
        assertEquals(50, motion.at(4).lat() / M, 0.01);
        assertTrue(motion.settled(4));
    }

    @Test
    void turnsTheShortWayThroughNorth() {
        fix(0, 0, 350);
        fix(1, 50, 0);
        double h = motion.at(1.9).headingDeg();
        assertTrue(h > 2 && h < 12, "heading " + h);
        assertEquals(355, midway(350, 0), 6);
    }

    private double midway(double from, double to) {
        SurfaceMotion m = new SurfaceMotion();
        m.update(0, 0, 0, from, from, true, R);
        m.update(1, 0, 0, to, to, true, R);
        return m.at(1.05).headingDeg();
    }

    @Test
    void movingToAnotherPlaceDoesNotGlideThere() {
        fix(0, 0, 0);
        motion.update(1, 40, -170, 90, 90, true, R);
        assertEquals(40, motion.at(1).lat(), 1e-9);
        assertEquals(40, motion.at(1.9).lat(), 1e-9);
    }

    @Test
    void crossesTheDateLine() {
        motion.update(0, 0, 179.999, 90, 90, true, R);
        motion.update(1, 0, -179.999, 90, 90, true, R);
        assertEquals(-179.998, motion.at(1.5).lon(), 0.0011);
    }

    @Test
    void headingsNearNorthAreDegrees() {
        assertEquals(5.0, BiologyTabPanel.statusHeadingToDegrees(5.0), 1e-9);
        assertEquals(229.0, BiologyTabPanel.statusHeadingToDegrees(-131.0), 1e-9);
    }
}
