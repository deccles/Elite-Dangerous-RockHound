package org.dce.ed.ui;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import javax.swing.SwingUtilities;

import org.dce.ed.state.BodyInfo;
import org.dce.ed.systemmap.SystemMapFixtureLoader;
import org.dce.ed.util.SystemOrbitGeometry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A refresh may add bodies to the map; it must not take the camera away from the player. */
class SystemPlanMapPanelViewHoldTest {

    private static final String MANY_BODIES = "eol-prou-sv-a-c15-56.json";

    private static Map<Integer, BodyInfo> bodies(String fixture) throws Exception {
        return new HashMap<>(SystemMapFixtureLoader.loadClasspath(fixture).toBodies());
    }

    private static Map<Integer, BodyInfo> withoutLast(Map<Integer, BodyInfo> all) {
        TreeMap<Integer, BodyInfo> fewer = new TreeMap<>(all);
        fewer.pollLastEntry();
        return new HashMap<>(fewer);
    }

    private static void refresh(SystemPlanMapPanel panel, Map<Integer, BodyInfo> bodies) {
        panel.setScene(bodies, SystemOrbitGeometry.bodyPositionsMetres(bodies, Instant.EPOCH, false), null, null,
                null, false, Instant.EPOCH);
    }

    private static SystemPlanMapPanel panelShowing(Map<Integer, BodyInfo> bodies) {
        SystemPlanMapPanel panel = new SystemPlanMapPanel();
        panel.setSize(900, 700);
        refresh(panel, bodies);
        return panel;
    }

    private static void assertSameView(double[] before, double[] after) {
        assertEquals(before[2], after[2], before[2] * 1e-6, "scale (px per metre)");
        assertEquals(before[0], after[0], 0.01 / before[2], "view centre x");
        assertEquals(before[1], after[1], 0.01 / before[2], "view centre y");
    }

    /* 7.9 and 8.1 straddle the zoom at which subsystem centring starts. */
    @ParameterizedTest
    @ValueSource(doubles = { 1.5, 3.0, 7.9, 8.1, 200.0 })
    void chosenViewSurvivesRefreshOfSameBodies(double zoom) throws Exception {
        Map<Integer, BodyInfo> all = bodies(MANY_BODIES);
        SystemPlanMapPanel panel = panelShowing(all);
        panel.zoomFactorForTests(zoom);
        panel.panForTests(140, -90);
        double[] before = panel.viewForTests();
        for (int i = 0; i < 3; i++) {
            refresh(panel, all);
            assertSameView(before, panel.viewForTests());
        }
    }

    @ParameterizedTest
    @ValueSource(doubles = { 3.0, 7.9, 8.1 })
    void chosenViewSurvivesNewBodyInSameSystem(double zoom) throws Exception {
        Map<Integer, BodyInfo> all = bodies(MANY_BODIES);
        SystemPlanMapPanel panel = panelShowing(withoutLast(all));
        panel.zoomFactorForTests(zoom);
        panel.panForTests(60, 40);
        double[] before = panel.viewForTests();
        int plotted = panel.dotsForTests().size();
        refresh(panel, all);
        assertEquals(plotted + 1, panel.dotsForTests().size(), "the new body is on the map");
        assertSameView(before, panel.viewForTests());
    }

    @Test
    void untouchedFitViewStillFramesEveryNewBody() throws Exception {
        Map<Integer, BodyInfo> all = bodies(MANY_BODIES);
        TreeMap<Integer, BodyInfo> known = new TreeMap<>();
        SystemPlanMapPanel panel = new SystemPlanMapPanel();
        panel.setSize(900, 700);
        for (Map.Entry<Integer, BodyInfo> e : new TreeMap<>(all).entrySet()) {
            known.put(e.getKey(), e.getValue());
            refresh(panel, new HashMap<>(known));
            double[] view = panel.viewForTests();
            for (Integer id : known.keySet()) {
                if (panel.hasBodyDotForTests(id.intValue())) {
                    assertTrue(Math.abs(panel.dotWorldXForTests(id.intValue()) - view[0]) * view[2] <= 450.0
                            && Math.abs(panel.dotWorldYForTests(id.intValue()) - view[1]) * view[2] <= 350.0,
                            "body " + id + " on screen with " + known.size() + " bodies known");
                }
            }
        }
    }

    @Test
    void jumpToAnotherSystemFramesItFromScratch() throws Exception {
        Map<Integer, BodyInfo> next = bodies("eol-prou-tv-a-c15-43.json");
        SystemPlanMapPanel panel = panelShowing(bodies(MANY_BODIES));
        panel.zoomFactorForTests(40.0);
        panel.panForTests(300, 200);
        refresh(panel, next);
        assertArrayEquals(panelShowing(next).viewForTests(), panel.viewForTests(), 1e-12);
    }

    @Test
    void wheelOnALoneStarDoesNotStopTheFirstPlanetsBeingFramed() throws Exception {
        TreeMap<Integer, BodyInfo> all = new TreeMap<>(bodies(MANY_BODIES));
        SystemPlanMapPanel panel = panelShowing(new HashMap<>(Map.of(all.firstKey(), all.firstEntry().getValue())));
        panel.zoomFactorForTests(50.0);
        refresh(panel, all);
        assertArrayEquals(panelShowing(all).viewForTests(), panel.viewForTests(), 1e-9);
    }

    @Test
    void newBodyDoesNotStopAFlyTo() throws Exception {
        Map<Integer, BodyInfo> all = bodies(MANY_BODIES);
        SwingUtilities.invokeAndWait(() -> {
            SystemPlanMapPanel panel = panelShowing(withoutLast(all));
            panel.focusCameraOnHudTargetSubsystem(8);
            assertTrue(panel.cameraHopActiveForTests(), "fly-to started");
            refresh(panel, all);
            assertTrue(panel.cameraHopActiveForTests(), "fly-to still running");
            panel.clearScene();
        });
    }

    @Test
    void dotsStayInTheSamePlaneWhileMoreBodiesArrive() throws Exception {
        Map<Integer, BodyInfo> all = bodies(MANY_BODIES);
        SystemPlanMapPanel panel = panelShowing(withoutLast(all));
        List<Integer> before = List.of(panel.mapModelForTests().projectionAxis0(),
                panel.mapModelForTests().projectionAxis1());
        panel.zoomFactorForTests(3.0);
        refresh(panel, all);
        assertEquals(before, List.of(panel.mapModelForTests().projectionAxis0(),
                panel.mapModelForTests().projectionAxis1()));
    }
}
