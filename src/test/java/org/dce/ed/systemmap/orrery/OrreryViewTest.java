package org.dce.ed.systemmap.orrery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.image.BufferedImage;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.dce.ed.logreader.EliteLogEvent;
import org.dce.ed.state.BodyInfo;
import org.dce.ed.state.SystemEventProcessor;
import org.dce.ed.state.SystemState;
import org.junit.jupiter.api.Test;

class OrreryViewTest {

    private static final long SECOND = 1_000_000_000L;
    private static final Instant NOW = Instant.parse("2026-12-20T00:00:00Z");

    private long clock = SECOND;

    private OrreryView shown(String system, Integer ship, Integer target) throws Exception {
        OrreryView v = new OrreryView();
        v.setFrame(new OrreryCamera.Frame(300, 200, 250, 160));
        v.setOrrery(Orrery.build(RealSystems.bodies(system), NOW), system, ship, target, clock);
        return v;
    }

    private static Orrery.Node named(OrreryView v, String label) {
        return v.orrery().nodes().stream().filter(n -> Orrery.label(n).equals(label)).findFirst().orElseThrow();
    }

    /** Plays the flight to its end, checking that it is smooth all the way. */
    private void land(OrreryView v) {
        OrreryCamera before = v.camera(clock);
        for (int i = 0; i < 400 && v.moving(); i++) {
            clock += SECOND / 60;
            OrreryCamera c = v.camera(clock);
            assertTrue(Double.isFinite(c.scale()) && c.scale() > 0, "scale " + c.scale());
            assertTrue(Math.abs(Math.log(c.scale() / before.scale())) < 1, "jumped in one frame");
            before = c;
        }
        assertFalse(v.moving());
        assertTrue(before.looksLike(OrreryCamera.fit(v.focus(), Math.toRadians(v.leanDegrees()), v.yaw(), v.frame())));
    }

    @Test
    void aNewTargetAlwaysMovesTheMapEvenAfterLookingElsewhere() throws Exception {
        OrreryView v = shown("two-stars-many-moons", 0, null);
        Orrery.Node a13 = named(v, "A 13");
        v.open(a13, clock);
        land(v);
        assertSame(a13, v.focus());
        assertFalse(v.following());
        Orrery.Node moon = named(v, "A 14 b");
        v.targeted(moon.id, clock);
        land(v);
        assertEquals("A 14", Orrery.label(v.focus()));
        assertTrue(v.following());
    }

    @Test
    void anApproachOpensTheBodysOwnMoons() throws Exception {
        OrreryView v = shown("two-stars-many-moons", 0, null);
        v.approached(named(v, "A 13").id, clock);
        land(v);
        assertEquals("A 13", Orrery.label(v.focus()));
        v.approached(named(v, "A 14 b").id, clock);
        land(v);
        assertEquals("A 14", Orrery.label(v.focus()));
    }

    @Test
    void scansNeverMoveTheMap() throws Exception {
        for (String system : RealSystems.ALL) {
            SystemState state = new SystemState();
            SystemEventProcessor processor = new SystemEventProcessor("test", state);
            OrreryView v = new OrreryView();
            v.setFrame(new OrreryCamera.Frame(300, 200, 250, 160));
            int opened = Integer.MIN_VALUE;
            double yaw = 0;
            boolean chosen = false;
            for (EliteLogEvent e : RealSystems.events(system)) {
                processor.handleEvent(e);
                Orrery o = Orrery.build(state.getBodies(), NOW);
                if (o == null) {
                    continue;
                }
                v.setOrrery(o, system, null, null, clock);
                if (!chosen) {
                    Orrery.Node family = o.nodes().stream().filter(n -> n.up != null && n.name != null && !n.kids.isEmpty())
                            .findFirst().orElse(null);
                    if (family != null) {
                        v.open(family, clock);
                        land(v);
                        opened = family.id;
                        yaw = v.yaw();
                        chosen = true;
                    }
                } else {
                    assertEquals(opened, v.focus().id, system);
                    assertEquals(yaw, v.yaw(), 0, system);
                    assertFalse(v.following());
                }
                land(v);
            }
            assertTrue(chosen, system);
        }
    }

    @Test
    void aTargetThatIsNotScannedYetIsReachedOnceItIs() throws Exception {
        Map<Integer, BodyInfo> all = RealSystems.bodies("two-stars-many-moons");
        OrreryView v = shown("two-stars-many-moons", null, null);
        int moon = named(v, "A 13 b").id;
        Map<Integer, BodyInfo> some = new java.util.TreeMap<>(all);
        some.remove(Integer.valueOf(moon));
        v.setOrrery(Orrery.build(some, NOW), "again", null, null, clock);
        assertNull(v.orrery().node(moon));
        v.targeted(moon, clock);
        land(v);
        assertNull(v.focus().up);
        v.setOrrery(Orrery.build(all, NOW), "again", null, null, clock);
        land(v);
        assertEquals("A 13", Orrery.label(v.focus()));
    }

    @Test
    void anotherSystemStartsFromItsWholeView() throws Exception {
        OrreryView v = shown("two-stars-many-moons", null, null);
        v.open(named(v, "A 13"), clock);
        v.setOrrery(Orrery.build(RealSystems.bodies("three-stars"), NOW), "other", null, null, clock);
        assertSame(v.orrery().root(), v.focus());
        assertFalse(v.moving());
        assertFalse(v.out(clock));
    }

    @Test
    void everyFamilyCanBeOpenedAndItsMembersAreInThePicture() throws Exception {
        for (String system : RealSystems.ALL) {
            OrreryView v = shown(system, null, null);
            v.setAnimated(false);
            for (Orrery.Node n : v.orrery().nodes()) {
                if (n.kids.isEmpty()) {
                    continue;
                }
                v.open(n, clock);
                for (Orrery.Node k : n.kids) {
                    double[] p = v.camera(clock).project(k.shown, v.frame());
                    assertTrue(Math.abs(p[0] - 300) <= 251 && Math.abs(p[1] - 200) <= 161, system + " " + k);
                }
            }
        }
    }

    @Test
    void clickingABodyOpensItAndClickingEmptySpaceGoesBackOut() throws Exception {
        OrreryPanel panel = new OrreryPanel();
        panel.setSize(620, 432);
        panel.setScene(RealSystems.bodies("four-stars"), "four-stars", null, null, null, NOW, null);
        paint(panel);
        OrreryView v = panel.viewForTests();
        Orrery.Node planet = named(v, "ABCD 4");
        panel.clickAt(panel.placeForTests(planet.id));
        assertEquals("ABCD 4", Orrery.label(v.focus()));
        paint(panel);
        assertTrue(panel.namesForTests().containsAll(planet.kids.stream().map(Orrery::label).toList()), "every moon is named");
        panel.clickAt(new Point(20, 380));
        assertSame(v.orrery().root(), v.focus());
        paint(panel);
        panel.wheel(panel.placeForTests(planet.id), -1);
        assertEquals("ABCD 4", Orrery.label(v.focus()));
        panel.clearScene();
        paint(panel);
        assertEquals(List.of(), panel.namesForTests());
    }

    @Test
    void comingCloseToABodyMovesInOnce() throws Exception {
        OrreryPanel panel = new OrreryPanel();
        panel.setSize(620, 432);
        Map<Integer, BodyInfo> bodies = RealSystems.bodies("four-stars");
        panel.setScene(bodies, "s", null, null, null, NOW, null);
        OrreryView v = panel.viewForTests();
        int planet = named(v, "ABCD 4").id;
        panel.setScene(bodies, "s", planet, planet, null, NOW, null);
        assertEquals("ABCD 4", Orrery.label(v.focus()));
        paint(panel);
        panel.clickAt(new Point(20, 380));
        assertNull(v.focus().up);
        panel.setScene(bodies, "s", planet, null, null, NOW, null);
        panel.setScene(bodies, "s", planet, planet, null, NOW, null);
        assertNull(v.focus().up, "the same body does not pull the map back");
    }

    private static void paint(OrreryPanel panel) {
        BufferedImage image = new BufferedImage(panel.getWidth(), panel.getHeight(), BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        panel.paintMap(g, System.nanoTime());
        g.dispose();
    }
}
