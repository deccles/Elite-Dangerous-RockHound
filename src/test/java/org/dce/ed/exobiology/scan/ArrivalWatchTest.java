package org.dce.ed.exobiology.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;

class ArrivalWatchTest {

    private static final double RADIUS = 550_000;
    private static final long READY = StatusFile.SUPERCRUISE | StatusFile.ANALYSIS_MODE;

    private final ArrivalWatch watch = new ArrivalWatch(body -> true);
    private Instant now = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void normalApproachesStart() {
        assertTrue(fly(700_000, 30_000, 0, 0.96, READY, 1), "straight in");
        assertTrue(fly(700_000, 30_000, 1.1, 0.96, READY, 1), "aimed at the edge");
    }

    @Test
    void overshootsAndMissesDoNotStart() {
        assertFalse(fly(800_000, 110_000, 0, 1, READY, 1), "overshoot");
        assertFalse(fly(800_000, 110_000, 1.3, 1, READY, 1), "fast near miss");
        assertFalse(fly(700_000, 30_000, 1.6, 1, READY, 1), "slower wide miss");
    }

    @Test
    void slowingDownInTimeStillStarts() {
        assertTrue(fly(900_000, 100_000, 0.3, 0.72, READY, 1));
    }

    @Test
    void waitsForFireGroupAndAnalysisModeAndSaysSo() {
        assertFalse(fly(700_000, 30_000, 0, 0.96, READY, 0));
        assertFalse(fly(700_000, 30_000, 0, 0.96, StatusFile.SUPERCRUISE, 1));
        watch.arrived(at(0, 900_000, READY, 0, 0), 'B');
        assertFalse(watch.arrived(at(0, 870_000, READY, 0, 0), 'B'));
        assertEquals("fire group B is not selected", watch.waiting());
        assertTrue(watch.arrived(at(0, 840_000, READY, 1, 0), 'B'));
    }

    @Test
    void startsOncePerVisit() {
        watch.arrived(at(0, 900_000, READY, 1, 0), 'B');
        assertTrue(watch.arrived(at(0, 870_000, READY, 1, 0), 'B'));
        assertFalse(watch.arrived(at(0, 840_000, READY, 1, 0), 'B'));
    }

    @Test
    void anOpenPanelOrLeavingDoesNotStart() {
        watch.arrived(at(0, 900_000, READY, 1, 2), 'B');
        assertFalse(watch.arrived(at(0, 870_000, READY, 1, 2), 'B'));
        assertFalse(watch.arrived(at(0, 900_000, READY, 1, 0), 'B'));
    }

    /** A straight line with one reading a second; {@code aim} is the closest it comes to the centre, in radii. */
    private boolean fly(double altitude, double speed, double aim, double slow, long flags, int group) {
        now = now.plusSeconds(60);
        assertFalse(watch.arrived(new StatusFile.Reading("", new JsonObject(), now), 'B')); // forget the last visit
        double b = aim * RADIUS;
        double x = -Math.sqrt(Math.pow(RADIUS + altitude, 2) - b * b);
        for (int i = 0; i < 60; i++) {
            double r = Math.hypot(x, b);
            if (r < RADIUS) {
                return false;
            }
            if (watch.arrived(at(Math.toDegrees(Math.atan2(x, b)), r - RADIUS, flags, group, 0), 'B')) {
                return true;
            }
            x += speed;
            speed *= slow;
        }
        return false;
    }

    private StatusFile.Reading at(double lon, double altitude, long flags, int group, int focus) {
        JsonObject o = new JsonObject();
        o.addProperty("BodyName", "P");
        o.addProperty("Latitude", 0);
        o.addProperty("Longitude", lon);
        o.addProperty("Altitude", altitude);
        o.addProperty("PlanetRadius", RADIUS);
        o.addProperty("Flags", flags);
        o.addProperty("FireGroup", group);
        o.addProperty("GuiFocus", focus);
        now = now.plusSeconds(1);
        return new StatusFile.Reading("", o, now);
    }
}
