package org.dce.ed.systemmap.orrery;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import org.dce.ed.state.BodyInfo;
import org.dce.ed.util.SystemOrbitGeometry;

/** How far every body is from the one the commander is at. */
public final class OrreryDistances {

    private OrreryDistances() {
    }

    /**
     * Light seconds from the ship to every body. Bodies whose orbits are not fully scanned get the older estimate.
     *
     * @param latitudeDeg with the next three, the ship's place on {@code atBodyId}; {@code null} when it is not on a surface
     */
    public static Map<Integer, Double> fromShipLs(Map<Integer, BodyInfo> bodies, int atBodyId, Double latitudeDeg,
            Double longitudeDeg, Double altitudeM, Double planetRadiusM, Instant when) {
        Map<Integer, Double> out = new HashMap<>();
        if (bodies == null || bodies.isEmpty()) {
            return out;
        }
        Orrery orrery = Orrery.build(bodies, when);
        Map<Integer, double[]> exact = orrery != null ? orrery.exactPlacesMetres() : Map.of();
        double[] ship = SystemOrbitGeometry.shipPositionMetres(bodies, exact, atBodyId, latitudeDeg, longitudeDeg,
                altitudeM, planetRadiusM);
        if (ship == null || exact.size() < bodies.size()) {
            Map<Integer, double[]> guessed = SystemOrbitGeometry.bodyPositionsMetres(bodies, when);
            double[] guessedShip = SystemOrbitGeometry.shipPositionMetres(bodies, guessed, atBodyId, latitudeDeg,
                    longitudeDeg, altitudeM, planetRadiusM);
            addDistances(out, guessed, guessedShip);
        }
        addDistances(out, exact, ship);
        return out;
    }

    private static void addDistances(Map<Integer, Double> out, Map<Integer, double[]> places, double[] from) {
        if (from == null) {
            return;
        }
        for (Map.Entry<Integer, double[]> e : places.entrySet()) {
            double[] p = e.getValue();
            double m = Math.sqrt((p[0] - from[0]) * (p[0] - from[0]) + (p[1] - from[1]) * (p[1] - from[1])
                    + (p[2] - from[2]) * (p[2] - from[2]));
            if (Double.isFinite(m)) {
                out.put(e.getKey(), Double.valueOf(m / SystemOrbitGeometry.LIGHT_SECOND_METRES));
            }
        }
    }
}
