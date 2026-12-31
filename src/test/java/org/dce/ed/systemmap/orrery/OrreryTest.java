package org.dce.ed.systemmap.orrery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.dce.ed.state.BodyInfo;
import org.junit.jupiter.api.Test;

class OrreryTest {

    /** The game logs every body's distance from the arrival star at the moment of the scan. */
    @Test
    void everyBodyIsWhereTheGameSaysItIs() throws Exception {
        int checked = 0;
        for (String system : RealSystems.ALL) {
            Map<Integer, BodyInfo> bodies = RealSystems.bodies(system);
            for (Map.Entry<Integer, BodyInfo> e : bodies.entrySet()) {
                BodyInfo b = e.getValue();
                if (b.isScanBarycentreRow()) {
                    continue;
                }
                Orrery o = Orrery.build(bodies, RealSystems.scannedAt(b));
                Orrery.Node arrival = o.nodes().stream().filter(n -> n.star && n.name != null)
                        .min((x, y) -> Double.compare(x.body.getDistanceLs(), y.body.getDistanceLs())).orElseThrow();
                Orrery.Node n = o.node(e.getKey().intValue());
                assertTrue(n.exact, system + " " + n + " is fully scanned");
                double[] p = n.place;
                double[] a = arrival.place;
                double ls = Math.sqrt(Math.pow(p[0] - a[0], 2) + Math.pow(p[1] - a[1], 2) + Math.pow(p[2] - a[2], 2));
                assertEquals(b.getDistanceLs(), ls,
                        0.03 + 5e-7 * b.getDistanceLs(), system + " " + n);
                checked++;
            }
        }
        assertTrue(checked >= 187, "checked " + checked);
    }

    @Test
    void shipDistancesUseRealPlaces() throws Exception {
        Map<Integer, BodyInfo> bodies = RealSystems.bodies("three-stars");
        BodyInfo far = bodies.get(Integer.valueOf(48));
        Map<Integer, Double> ls = OrreryDistances.fromShipLs(bodies, 1, null, null, null, null, RealSystems.scannedAt(far));
        assertEquals(far.getDistanceLs(), ls.get(Integer.valueOf(48)).doubleValue(), 0.03);
        assertEquals(0, ls.get(Integer.valueOf(1)).doubleValue(), 1e-9);
    }

    @Test
    void familiesFollowTheJournal() throws Exception {
        Orrery o = Orrery.build(RealSystems.bodies("three-stars"), Instant.now());
        Orrery.Node pair = o.node(2);
        assertEquals("B + C", Orrery.label(pair));
        assertEquals(List.of("B", "C", "BC 1", "BC 2 + BC 3", "BC 4"), pair.kids.stream().map(Orrery::label).toList());
        assertEquals("System", Orrery.label(o.root()));
        assertEquals("AB 1 + AB 2 + AB 3", Orrery.label(Orrery.build(RealSystems.bodies("far-third-star"), Instant.now()).node(14)));
        assertEquals(13.1, o.node(1).tiltDegrees(), 0.1);
    }

    @Test
    void aVeryWideFamilyIsDrawnWithAShortenedGapAndNothingElseChanged() throws Exception {
        Orrery o = Orrery.build(RealSystems.bodies("one-far-planet"), Instant.now());
        Orrery.Node wide = o.nodes().stream().filter(n -> "A".equals(n.name)).findFirst().orElseThrow();
        assertFalse(wide.gaps.isEmpty());
        double nearest = wide.kids.get(0).shownFarLs();
        double farthest = wide.kids.get(wide.kids.size() - 1).shownFarLs();
        assertTrue(farthest / nearest < 40, "drawn " + farthest / nearest + " times as wide");
        double before = 0;
        for (Orrery.Node k : wide.kids) {
            assertTrue(k.shownNearLs() > before, k + " keeps its place in the order");
            before = k.shownFarLs();
            assertTrue(k.size <= 1 && k.size > 0);
            k.kids.forEach(m -> assertTrue(m.size <= k.size, "moons shrink with their planet"));
            assertEquals(k.farLs(), wide.realLs(k.shownFarLs()), k.farLs() * 1e-9, k + " can be measured");
            for (int i = 0; i < 3; i++) {
                assertEquals(k.offset[i] * k.size, k.shown[i] - wide.shown[i], 1e-6);
                assertEquals(k.offset[i], k.place[i] - wide.place[i], 1e-6, "its real place is untouched");
            }
        }
    }

    @Test
    void familiesThatFitStayTrueToScale() throws Exception {
        for (String system : RealSystems.ALL) {
            for (Orrery.Node n : Orrery.build(RealSystems.bodies(system), Instant.now()).nodes()) {
                if (n.kids.size() > 1 && n.kids.get(n.kids.size() - 1).farLs() < 25 * n.kids.get(0).farLs()) {
                    assertTrue(n.gaps.isEmpty(), system + " " + n);
                    n.kids.forEach(k -> assertEquals(n.size, k.size, 0));
                }
            }
        }
    }

    /** Whatever is known so far must give a complete tree: no crash, nothing lost, nothing endless. */
    @Test
    void anyScanOrderGivesACompleteTree() throws Exception {
        for (String system : RealSystems.ALL) {
            Map<Integer, BodyInfo> known = new HashMap<>();
            for (Map.Entry<Integer, BodyInfo> e : new TreeMap<>(RealSystems.bodies(system)).descendingMap().entrySet()) {
                known.put(e.getKey(), e.getValue());
                Orrery o = Orrery.build(known, Instant.now());
                if (o == null) {
                    assertTrue(known.values().stream().allMatch(BodyInfo::isScanBarycentreRow));
                    continue;
                }
                for (Map.Entry<Integer, BodyInfo> k : known.entrySet()) {
                    Orrery.Node n = o.node(k.getKey().intValue());
                    if (k.getValue().isScanBarycentreRow() && n == null) {
                        continue;
                    }
                    assertNotNull(n, system + " lost " + k.getValue().getBodyName());
                    assertTrue(Double.isFinite(n.place[0] + n.place[1] + n.place[2]), system + " " + n);
                    int depth = 0;
                    for (Orrery.Node q = n; q != o.root(); q = q.up) {
                        assertTrue(depth++ < 12, system + " " + n + " hangs off the root");
                    }
                }
            }
        }
    }

    @Test
    void aBodyWithoutOrbitDataIsPlacedButNotCalledExact() {
        BodyInfo star = body(0, "Sys", "K", 0);
        BodyInfo planet = body(3, "Sys 2", null, 812);
        BodyInfo moon = body(4, "Sys 2 a", null, 812);
        Orrery o = Orrery.build(Map.of(0, star, 3, planet, 4, moon), Instant.now());
        assertEquals(o.node(0), o.root());
        assertEquals(812, o.node(3).semiMajorLs, 1e-9);
        assertEquals(o.node(3), o.node(4).up);
        assertFalse(o.node(3).exact);
        assertNull(Orrery.build(Map.of(), Instant.now()));
    }

    private static BodyInfo body(int id, String name, String starType, double ls) {
        BodyInfo b = new BodyInfo();
        b.setBodyId(id);
        b.setBodyName(name);
        b.setStarSystem("Sys");
        b.setDistanceLs(ls);
        if (starType != null) {
            b.setStarType(starType);
        } else {
            b.setPlanetClass("Rocky body");
        }
        return b;
    }
}
