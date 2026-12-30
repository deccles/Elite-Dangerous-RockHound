package org.dce.ed;

/**
 * Carries the commander's position forward between Elite's status updates, which come only once a second, so the
 * biology map glides instead of jumping. Each update corrects the estimate gently. Times are in seconds.
 */
final class SurfaceMotion {

    record Pose(double lat, double lon, double headingDeg, double upDeg) {
    }

    /** Elite writes nothing while nothing changes, so with no update by now the commander has stopped. */
    private static final double LONGEST_S = 1.3;
    private static final double SETTLE_S = 0.2;
    /** Faster than anything near the ground: a jump to somewhere else, not movement. */
    private static final double JUMP_MPS = 20_000.0;

    private boolean active;
    private double time;
    private double lat;
    private double lon;
    private double radiusM;
    private double headingDeg;
    private double upDeg;
    private boolean upIsNose;
    private double northMps;
    private double eastMps;
    private double northMps2;
    private double eastMps2;
    private double turnDegPerS;
    // What the last estimate was off by when an update came in; fades to nothing.
    private double offNorthM;
    private double offEastM;
    private double offHeadingDeg;
    private double offUpDeg;

    void clear() {
        active = false;
    }

    boolean active() {
        return active;
    }

    /**
     * A status update. {@code upDeg} is the direction at the top of a heading-up map: the nose ({@code upIsNose},
     * which then turns with it) or the last direction of travel.
     */
    void update(double t, double newLat, double newLon, double newHeadingDeg, double newUpDeg, boolean newUpIsNose,
            double newRadiusM) {
        double dt = t - time;
        double north = Math.toRadians(newLat - lat) * newRadiusM;
        double east = Math.toRadians(turn(lon, newLon)) * newRadiusM * Math.cos(Math.toRadians(newLat));
        boolean wasStill = Math.hypot(northMps, eastMps) < 0.5;
        // Updates are exactly a second apart; what varies is when they are read. After standing still, the
        // movement is that of the last second.
        double span = Math.abs(dt - 1.0) < 0.25 || (dt > 1.25 && wasStill) ? 1.0 : dt;
        if (!active || newRadiusM != radiusM || dt <= 0 || Math.hypot(north, east) / Math.max(span, 0.1) > JUMP_MPS) {
            northMps = eastMps = northMps2 = eastMps2 = turnDegPerS = 0;
            offNorthM = offEastM = offHeadingDeg = offUpDeg = 0;
        } else {
            Pose shown = at(t);
            offNorthM = Math.toRadians(shown.lat() - newLat) * newRadiusM;
            offEastM = Math.toRadians(turn(newLon, shown.lon())) * newRadiusM * Math.cos(Math.toRadians(newLat));
            offHeadingDeg = turn(newHeadingDeg, shown.headingDeg());
            offUpDeg = turn(newUpDeg, shown.upDeg());
            if (span >= 0.25) {
                double n = north / span;
                double e = east / span;
                boolean steady = span < 1.25 && !wasStill;
                northMps2 = steady ? (n - northMps) / span : 0;
                eastMps2 = steady ? (e - eastMps) / span : 0;
                northMps = n;
                eastMps = e;
                turnDegPerS = 0.7 * turn(headingDeg, newHeadingDeg) / span;
            }
        }
        active = true;
        time = t;
        lat = newLat;
        lon = newLon;
        headingDeg = newHeadingDeg;
        upDeg = newUpDeg;
        upIsNose = newUpIsNose;
        radiusM = newRadiusM;
    }

    Pose at(double t) {
        double s = Math.max(0, t - time);
        if (settled(t)) {
            return new Pose(lat, lon, circle(headingDeg), circle(upDeg));
        }
        double go = Math.min(s, LONGEST_S);
        double fade = Math.exp(-s / SETTLE_S);
        double back = s <= LONGEST_S ? 1 : Math.exp(-(s - LONGEST_S) / SETTLE_S);
        double n = back * (northMps * go + northMps2 * go * go / 2) + offNorthM * fade;
        double e = back * (eastMps * go + eastMps2 * go * go / 2) + offEastM * fade;
        double turned = back * turnDegPerS * go;
        return new Pose(lat + Math.toDegrees(n / radiusM),
                wrap(lon + Math.toDegrees(e / radiusM / Math.max(0.01, Math.cos(Math.toRadians(lat))))),
                circle(headingDeg + turned + offHeadingDeg * fade),
                circle(upDeg + (upIsNose ? turned : 0) + offUpDeg * fade));
    }

    /** Whether the estimate has come to rest, so nothing needs drawing until the next update. */
    boolean settled(double t) {
        return !active || t - time > LONGEST_S + 5 * SETTLE_S;
    }

    double metresBetween(Pose a, Pose b) {
        return Math.hypot(Math.toRadians(a.lat() - b.lat()) * radiusM,
                Math.toRadians(turn(a.lon(), b.lon())) * radiusM * Math.cos(Math.toRadians(a.lat())));
    }

    /** The shorter way round from one angle to another, -180 to 180. */
    static double turn(double from, double to) {
        return wrap(to - from);
    }

    private static double wrap(double deg) {
        return ((deg + 180.0) % 360.0 + 360.0) % 360.0 - 180.0;
    }

    private static double circle(double deg) {
        return (deg % 360.0 + 360.0) % 360.0;
    }
}
