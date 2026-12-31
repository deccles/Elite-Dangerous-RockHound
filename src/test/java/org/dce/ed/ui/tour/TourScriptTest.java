package org.dce.ed.ui.tour;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;

import org.dce.ed.ui.tabdock.OverlayTabId;
import org.dce.ed.ui.tour.TourScript.Facts;
import org.dce.ed.ui.tour.TourScript.WindowMode;
import org.junit.jupiter.api.Test;

class TourScriptTest {

    private static final List<OverlayTabId> ALL = Arrays.asList(OverlayTabId.values());

    private static Facts facts(List<OverlayTabId> main, List<OverlayTabId> floating, WindowMode mode) {
        return new Facts(main, floating, mode, "F9", "F8", true);
    }

    private static List<String> ids(Facts f) {
        return TourScript.steps(f).stream().map(TourStep::id).toList();
    }

    private static TourStep step(Facts f, String id) {
        return TourScript.steps(f).stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void allTabsGiveEightSteps() {
        assertEquals(List.of("tabs", "pull-out", "put-back", "ROUTE", "SYSTEM", "BIOLOGY", "more-tabs", "window"),
                ids(facts(ALL, List.of(), WindowMode.WINDOW)));
    }

    @Test
    void hiddenTabsAreNotMentioned() {
        Facts f = facts(List.of(OverlayTabId.SYSTEM, OverlayTabId.COMBAT), List.of(), WindowMode.WINDOW);
        assertEquals(List.of("tabs", "pull-out", "put-back", "SYSTEM", "more-tabs", "window"), ids(f));
        TourStep more = step(f, "more-tabs");
        assertEquals(List.of(TourStep.Target.tab("COMBAT")), more.targets());
        assertFalse(more.body().contains("Mining"));
        assertEquals(List.of("tabs", "pull-out", "put-back", "SYSTEM", "window"),
                ids(facts(List.of(OverlayTabId.SYSTEM), List.of(), WindowMode.WINDOW)));
    }

    @Test
    void tabsInTheirOwnWindowsAreStillShown() {
        Facts f = facts(List.of(), List.of(OverlayTabId.ROUTE), WindowMode.OVERLAY);
        assertTrue(ids(f).contains("ROUTE"));
        assertEquals(TourStep.Part.TAB_STRIP, step(f, "pull-out").targets().get(0).part());
    }

    @Test
    void textFollowsTheWindowMode() {
        assertTrue(step(facts(ALL, List.of(), WindowMode.OVERLAY_FULL_PASS_THROUGH), "tabs").body()
                .contains("rest the pointer"));
        assertFalse(step(facts(ALL, List.of(), WindowMode.OVERLAY), "tabs").body().contains("rest the pointer"));
        assertTrue(step(facts(ALL, List.of(), WindowMode.WINDOW), "window").body().contains("F9 to come back"));
        assertTrue(step(facts(ALL, List.of(), WindowMode.OVERLAY), "window").body().contains("F9 for an ordinary"));
    }

    @Test
    void keysAndMapThatAreOffAreNotMentioned() {
        Facts off = new Facts(ALL, List.of(), WindowMode.WINDOW, null, null, false);
        for (TourStep s : TourScript.steps(off)) {
            assertFalse(s.body().contains("null") || s.body().contains("Press"), s.body());
        }
        assertFalse(step(off, "SYSTEM").body().contains("map"));
        assertTrue(step(facts(ALL, List.of(), WindowMode.WINDOW), "SYSTEM").body().contains("map"));
    }
}
