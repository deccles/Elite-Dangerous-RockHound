package org.dce.ed.systemmap.orrery;

import org.dce.ed.systemmap.orrery.Orrery.Node;

/**
 * A viewpoint without perspective, so equal distances look equal.
 *
 * @param at    the point in the middle of the picture, light seconds
 * @param scale pixels per light second
 * @param turn  rows are the directions that point right, up and towards the player
 */
record OrreryCamera(double[] at, double scale, double[][] turn) {

    /** Room for the picture: its middle, and how far things may reach from there. */
    record Frame(double midX, double midY, double halfW, double halfH) {
    }

    double[] project(double[] p, Frame f) {
        double[] v = Rot.times(turn, p[0] - at[0], p[1] - at[1], p[2] - at[2]);
        return new double[] { f.midX() + v[0] * scale, f.midY() - v[1] * scale, v[2] };
    }

    /** Looking at a family's plane: lean 0 is from above, 90 is edge on. */
    static double[][] look(Node family, double leanRad, double yaw) {
        double cp = Math.cos(leanRad);
        double sp = Math.sin(leanRad);
        double cy = Math.cos(yaw);
        double sy = Math.sin(yaw);
        return Rot.times(new double[][] { { cy, -sy, 0 }, { sy * cp, cy * cp, sp }, { -sy * sp, -cy * sp, cp } },
                Rot.transpose(family.familyPlane));
    }

    /** Frames the whole family, whatever its shape. */
    static OrreryCamera fit(Node family, double leanRad, double yaw, Frame f) {
        double[][] turn = look(family, leanRad, yaw);
        double reachX = 0;
        double reachY = 0;
        for (Node k : family.kids) {
            double[][] path = k.path();
            for (int i = 0; i < path.length; i += 2) {
                double[] v = Rot.times(turn, path[i]);
                reachX = Math.max(reachX, (Math.abs(v[0]) + k.radiusLs()) * k.size);
                reachY = Math.max(reachY, (Math.abs(v[1]) + k.radiusLs()) * k.size);
            }
        }
        if (reachX <= 0 && reachY <= 0) {
            reachX = reachY = Math.max(family.radiusLs() * family.size * 8, 1e-3);
        }
        double scale = Math.min(f.halfW() / Math.max(reachX, 1e-9), f.halfH() / Math.max(reachY, 1e-9));
        return new OrreryCamera(family.shown.clone(), scale, turn);
    }

    /** Leans over the hinge of the most tilted orbit, so its tilt shows, and turns as little as possible to get there. */
    static double bestYaw(Node family, double leanRad, double yawNow, double[][] turnNow) {
        Node most = null;
        for (Node k : family.kids) {
            if (most == null || k.tiltDegrees() > most.tiltDegrees()) {
                most = k;
            }
        }
        double[] choices;
        if (most != null && most.tiltDegrees() > 3) {
            double[] n = Rot.times(Rot.transpose(family.familyPlane), Rot.up(most.orbit));
            double w = Math.PI / 2 - Math.atan2(n[0], -n[1]);
            choices = new double[] { w, w + Math.PI };
        } else {
            choices = new double[24];
            for (int i = 0; i < choices.length; i++) {
                choices[i] = yawNow + i * Math.PI * 2 / choices.length;
            }
        }
        double best = choices[0];
        double bestTrace = Double.NEGATIVE_INFINITY;
        double[][] back = Rot.transpose(turnNow);
        for (double y : choices) {
            double t = Rot.trace(Rot.times(look(family, leanRad, y), back));
            if (t > bestTrace + 1e-9) {
                bestTrace = t;
                best = y;
            }
        }
        return best;
    }

    /** Part of the way to another viewpoint. The place flown to (or from) glides evenly while the scale changes. */
    OrreryCamera towards(OrreryCamera to, double progress) {
        double u = progress * progress * (3 - 2 * progress);
        double s = scale * Math.pow(to.scale / scale, u);
        double[] p = new double[3];
        for (int i = 0; i < 3; i++) {
            p[i] = to.scale >= scale
                    ? to.at[i] - (to.at[i] - at[i]) * scale * (1 - u) / s
                    : at[i] + (to.at[i] - at[i]) * to.scale * u / s;
        }
        return new OrreryCamera(p, s, Rot.between(turn, to.turn, u));
    }

    /** True when nobody could see the difference. */
    boolean looksLike(OrreryCamera o) {
        double moved = Math.hypot(Math.hypot(at[0] - o.at[0], at[1] - o.at[1]), at[2] - o.at[2]) * scale;
        return moved < 0.5 && Math.abs(o.scale / scale - 1) < 0.001 && Rot.trace(Rot.times(turn, Rot.transpose(o.turn))) > 3 - 1e-6;
    }
}
