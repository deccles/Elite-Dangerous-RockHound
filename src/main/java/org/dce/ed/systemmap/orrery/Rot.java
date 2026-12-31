package org.dce.ed.systemmap.orrery;

/** 3x3 rotation matrices (row major) and vectors, for nesting one orbit's plane inside another. */
final class Rot {

    static final double[][] IDENTITY = { { 1, 0, 0 }, { 0, 1, 0 }, { 0, 0, 1 } };

    private Rot() {
    }

    static double[][] aboutX(double a) {
        double c = Math.cos(a);
        double s = Math.sin(a);
        return new double[][] { { 1, 0, 0 }, { 0, c, -s }, { 0, s, c } };
    }

    static double[][] aboutZ(double a) {
        double c = Math.cos(a);
        double s = Math.sin(a);
        return new double[][] { { c, -s, 0 }, { s, c, 0 }, { 0, 0, 1 } };
    }

    static double[][] times(double[][] a, double[][] b) {
        double[][] out = new double[3][3];
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                out[i][j] = a[i][0] * b[0][j] + a[i][1] * b[1][j] + a[i][2] * b[2][j];
            }
        }
        return out;
    }

    static double[] times(double[][] a, double x, double y, double z) {
        return new double[] {
                a[0][0] * x + a[0][1] * y + a[0][2] * z,
                a[1][0] * x + a[1][1] * y + a[1][2] * z,
                a[2][0] * x + a[2][1] * y + a[2][2] * z };
    }

    static double[] times(double[][] a, double[] v) {
        return times(a, v[0], v[1], v[2]);
    }

    /** The inverse, for a rotation. */
    static double[][] transpose(double[][] a) {
        return new double[][] {
                { a[0][0], a[1][0], a[2][0] },
                { a[0][1], a[1][1], a[2][1] },
                { a[0][2], a[1][2], a[2][2] } };
    }

    /** The plane's upward direction: where the rotation sends the z axis. */
    static double[] up(double[][] a) {
        return new double[] { a[0][2], a[1][2], a[2][2] };
    }

    static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    static double trace(double[][] a) {
        return a[0][0] + a[1][1] + a[2][2];
    }

    /** Part {@code u} (0 to 1) of the way from {@code from} to {@code to}, turning about the one axis that joins them. */
    static double[][] between(double[][] from, double[][] to, double u) {
        double[][] m = times(to, transpose(from));
        double angle = Math.acos(Math.max(-1, Math.min(1, (trace(m) - 1) / 2)));
        if (angle < 1e-5) {
            return to;
        }
        double x = m[2][1] - m[1][2];
        double y = m[0][2] - m[2][0];
        double z = m[1][0] - m[0][1];
        double len = Math.sqrt(x * x + y * y + z * z);
        if (len < 1e-6) {
            /* Half a turn: m = 2nn' - 1, so the largest column of m + 1 points along the axis. */
            int k = m[0][0] >= m[1][1] && m[0][0] >= m[2][2] ? 0 : m[1][1] >= m[2][2] ? 1 : 2;
            x = m[0][k] + (k == 0 ? 1 : 0);
            y = m[1][k] + (k == 1 ? 1 : 0);
            z = m[2][k] + (k == 2 ? 1 : 0);
            len = Math.sqrt(x * x + y * y + z * z);
        }
        x /= len;
        y /= len;
        z /= len;
        double c = Math.cos(angle * u);
        double s = Math.sin(angle * u);
        double k = 1 - c;
        return times(new double[][] {
                { c + x * x * k, x * y * k - z * s, x * z * k + y * s },
                { y * x * k + z * s, c + y * y * k, y * z * k - x * s },
                { z * x * k - y * s, z * y * k + x * s, c + z * z * k } }, from);
    }
}
