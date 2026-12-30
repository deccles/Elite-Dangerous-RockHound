package org.dce.ed.exobiology;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;

import org.junit.jupiter.api.Test;

class GenusPatchMapTest {

    private static final int W = 720;
    private static final int H = 360;

    private static byte[] seen() {
        byte[] a = new byte[W * H];
        java.util.Arrays.fill(a, (byte) GenusPatchMap.ABSENT);
        return a;
    }

    private static void set(byte[] a, double lat, double lon, int v) {
        a[(int) ((90 - lat) * 2) * W + (int) ((lon + 180) * 2)] = (byte) v;
    }

    @Test
    void readsNorthUpAndWestLeft() {
        byte[] a = new byte[W * H];
        set(a, -8.7, -84.1, GenusPatchMap.PRESENT);
        GenusPatchMap m = new GenusPatchMap(W, H, 600_000, a);
        assertEquals(GenusPatchMap.PRESENT, m.at(-8.7, -84.1));
        assertEquals(GenusPatchMap.UNSEEN, m.at(8.7, -84.1));
        assertEquals(GenusPatchMap.UNSEEN, m.at(-8.7, 84.1));
    }

    @Test
    void prefersTheInsideOfAPatchToACloserSpeck() {
        byte[] a = seen();
        set(a, 0.1, 1.1, GenusPatchMap.PRESENT);
        set(a, 0.1, 5.1, GenusPatchMap.PRESENT_INSIDE);
        GenusPatchMap.Target t = new GenusPatchMap(W, H, 600_000, a).nearest(0.1, 0.1);
        assertEquals(5.25, t.lon(), 0.01);
        assertFalse(t.here());
    }

    @Test
    void findsAPatchAcrossTheDateLine() {
        byte[] a = seen();
        set(a, 0.1, -179.4, GenusPatchMap.PRESENT_INSIDE);
        set(a, 0.1, 170.1, GenusPatchMap.PRESENT_INSIDE);
        assertEquals(-179.25, new GenusPatchMap(W, H, 600_000, a).nearest(0.1, 179.0).lon(), 0.01);
    }

    @Test
    void saysWhenThereIsNoneAndWhenAlreadyThere() {
        byte[] a = seen();
        assertNull(new GenusPatchMap(W, H, 600_000, a).nearest(0, 0));
        assertNull(new GenusPatchMap(W, H, 600_000, new byte[W * H]).nearest(0, 0));
        set(a, 0.1, 0.1, GenusPatchMap.PRESENT);
        assertTrue(new GenusPatchMap(W, H, 600_000, a).nearest(0.1, 0.1).here());
    }

    @Test
    void nearestMatchesACheckOfEveryCell() {
        Random rnd = new Random(7);
        byte[] a = seen();
        for (int i = 0; i < 200; i++) {
            a[rnd.nextInt(a.length)] = GenusPatchMap.PRESENT_INSIDE;
        }
        GenusPatchMap m = new GenusPatchMap(W, H, 600_000, a);
        for (int i = 0; i < 50; i++) {
            double lat = rnd.nextDouble() * 170 - 85;
            double lon = rnd.nextDouble() * 360 - 180;
            double best = 9;
            for (int k = 0; k < a.length; k++) {
                if (a[k] == GenusPatchMap.PRESENT_INSIDE) {
                    best = Math.min(best, angle(lat, lon, 90 - (k / W + 0.5) / 2, -180 + (k % W + 0.5) / 2));
                }
            }
            GenusPatchMap.Target t = m.nearest(lat, lon);
            assertEquals(best, t.here() ? best : angle(lat, lon, t.lat(), t.lon()), 1e-6);
        }
    }

    private static double angle(double a, double b, double c, double d) {
        double p = Math.toRadians(a);
        double q = Math.toRadians(c);
        return Math.acos(Math.min(1, Math.sin(p) * Math.sin(q) + Math.cos(p) * Math.cos(q) * Math.cos(Math.toRadians(d - b))));
    }
}
