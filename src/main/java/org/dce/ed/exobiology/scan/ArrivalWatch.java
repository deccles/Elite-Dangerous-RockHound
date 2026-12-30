package org.dce.ed.exobiology.scan;

import java.time.Duration;
import java.time.Instant;
import java.util.function.Predicate;

/**
 * Decides from Status.json readings when to start the automatic scan: once per visit, flying towards a planet that
 * has been mapped, with the time and the settings to finish it. While something is in the way it keeps looking, so
 * slowing down or selecting the right fire group still starts it.
 */
final class ArrivalWatch {

    /** Coordinates also drop out for a moment now and then, so a visit is only forgotten after a while. */
    private static final Duration FORGET = Duration.ofSeconds(20);
    /** Below this there is no time left to finish. */
    private static final double LOWEST_M = 200_000;
    private static final double FALLING_MPS = 3_000;
    /** A normal approach is 15 to 25 seconds out all the way down; an overshoot is under 10. */
    private static final double SECONDS_LEFT = 10;
    /** How close a straight line must come to the centre, in radii. Orbits are entered by aiming at the edge. */
    private static final double WIDEST = 1.25;

    private final Predicate<String> mapped;
    private String body;
    private boolean done;
    private StatusFile.Reading last;
    private String waiting;

    ArrivalWatch(Predicate<String> mapped) {
        this.mapped = mapped;
    }

    /** What the scan is waiting for, or null. */
    String waiting() {
        return waiting;
    }

    /** No automatic scan for the rest of this visit. */
    void done() {
        done = true;
    }

    /** True once, when the scan should start. */
    boolean arrived(StatusFile.Reading s, char scannerGroup) {
        if (!s.hasPosition() || s.bodyName() == null) {
            if (last != null && Duration.between(last.written(), s.written()).compareTo(FORGET) > 0) {
                body = null;
                last = null;
                waiting = null;
            }
            return false;
        }
        if (!s.bodyName().equals(body)) {
            body = s.bodyName();
            done = false;
            last = null;
            waiting = null;
        }
        StatusFile.Reading before = last;
        last = s;
        double seconds = before == null ? 0 : Duration.between(before.written(), s.written()).toNanos() / 1e9;
        if (done || seconds <= 0) {
            return false;
        }
        double altitude = s.number("Altitude");
        double radius = s.number("PlanetRadius");
        double falling = (before.number("Altitude") - altitude) / seconds;
        if (!s.flag(StatusFile.SUPERCRUISE) || altitude < LOWEST_M || falling < FALLING_MPS) {
            return false; // leaving, orbiting or already low
        }
        if (!mapped.test(body)) {
            waiting = "it has no genus list yet; map it with probes";
        } else if (!s.flag(StatusFile.ANALYSIS_MODE)) {
            waiting = "the HUD is not in analysis mode";
        } else if (s.guiFocus() != 0 && !s.inScanner()) {
            waiting = "a panel or map is open";
        } else if (!s.inScanner() && s.fireGroup() != scannerGroup) {
            waiting = "fire group " + scannerGroup + " is not selected";
        } else {
            waiting = overshoot(altitude, radius, falling, sideways(before, s) / seconds);
        }
        done = waiting == null;
        return done;
    }

    /** Why the ship will not arrive, or null. */
    static String overshoot(double altitude, double radius, double falling, double sideways) {
        double speed = Math.hypot(falling, sideways);
        if (altitude / speed < SECONDS_LEFT) {
            return "you are closing in too fast";
        }
        return (radius + altitude) * sideways / speed > WIDEST * radius ? "you are going to miss the planet" : null;
    }

    /** Metres moved around the planet between two readings. */
    private static double sideways(StatusFile.Reading a, StatusFile.Reading b) {
        double p1 = Math.toRadians(a.number("Latitude"));
        double p2 = Math.toRadians(b.number("Latitude"));
        double s = Math.sin((p2 - p1) / 2);
        double t = Math.sin(Math.toRadians(b.number("Longitude") - a.number("Longitude")) / 2);
        double h = s * s + Math.cos(p1) * Math.cos(p2) * t * t;
        return 2 * (b.number("PlanetRadius") + b.number("Altitude")) * Math.asin(Math.min(1, Math.sqrt(h)));
    }
}
