package org.dce.ed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.dce.ed.logreader.EliteLogEvent;
import org.dce.ed.logreader.EliteLogParser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class StationPadWarnerTest {

    private static final long SYSTEM = 3932277478106L;
    private static final String STATIONS = "["
            + "{\"stationName\":\"Jameson Memorial\",\"maxLandingPadSize\":3},"
            + "{\"stationName\":\"Tiny Outpost\",\"maxLandingPadSize\":2},"
            + "{\"stationName\":\"Small Hut\",\"maxLandingPadSize\":1}]";

    private final EliteLogParser parser = new EliteLogParser();
    private final List<String> warnings = new ArrayList<>();
    private int fetches;
    private StationPadWarner warner;

    @BeforeEach
    void setUp() {
        fetches = 0;
        warner = new StationPadWarner(address -> {
            fetches++;
            return STATIONS;
        }, Runnable::run);
        warner.setWarningCallback(warnings::add);
    }

    @Test
    void warnsWhenLargeShipTargetsMediumStation() {
        apply(loadout("anaconda"));
        apply(target("Tiny Outpost"));
        assertEquals(List.of("Can't dock at Tiny Outpost: Medium pads only, Anaconda needs Large"), warnings);
    }

    @Test
    void silentWhenPadsAreBigEnough() {
        apply(loadout("python"));
        apply(target("Tiny Outpost"));
        apply(target("Jameson Memorial"));
        assertTrue(warnings.isEmpty());
    }

    @Test
    void mediumShipWarnedAtSmallOnlyStation() {
        apply(loadout("python"));
        apply(target("Small Hut"));
        assertEquals(1, warnings.size());
    }

    @Test
    void smallShipsAndUnknownTargetsNeverWarnOrFetch() {
        apply(loadout("sidewinder"));
        apply(target("Small Hut"));
        assertEquals(0, fetches);
        apply(loadout("anaconda"));
        apply(target("Some Planet 3 a"));
        assertTrue(warnings.isEmpty());
    }

    @Test
    void warnsOncePerTargetAndCachesSystem() {
        apply(loadout("anaconda"));
        apply(target("Tiny Outpost"));
        apply(target("Tiny Outpost"));
        apply(target("Small Hut"));
        assertEquals(2, warnings.size());
        assertEquals(1, fetches);
    }

    @Test
    void shipSwapRechecksCurrentTarget() {
        apply(loadout("python"));
        apply(target("Tiny Outpost"));
        assertTrue(warnings.isEmpty());
        apply(loadout("anaconda"));
        apply(target("Tiny Outpost"));
        assertEquals(1, warnings.size());
    }

    @Test
    void dockedLandingPadsOverrideArdent() {
        apply("{\"timestamp\":\"2026-10-12T10:00:00Z\",\"event\":\"Docked\",\"StationName\":\"Jameson Memorial\","
                + "\"SystemAddress\":" + SYSTEM + ",\"LandingPads\":{\"Small\":4,\"Medium\":2,\"Large\":0}}");
        apply(loadout("anaconda"));
        apply(target("Jameson Memorial"));
        assertEquals(1, warnings.size());
    }

    @Test
    void offlineLookupDoesNotWarn() {
        warner = new StationPadWarner(address -> {
            throw new java.io.IOException("offline");
        }, Runnable::run);
        warner.setWarningCallback(warnings::add);
        apply(loadout("anaconda"));
        apply(target("Tiny Outpost"));
        assertTrue(warnings.isEmpty());
    }

    private void apply(String json) {
        EliteLogEvent event = parser.parseRecord(json);
        warner.applyJournalEvent(event);
    }

    private static String loadout(String ship) {
        return "{\"timestamp\":\"2026-10-12T10:00:00Z\",\"event\":\"Loadout\",\"Ship\":\"" + ship + "\"}";
    }

    private static String target(String name) {
        return "{\"timestamp\":\"2026-10-12T10:00:01Z\",\"event\":\"Status\",\"Flags\":16777240,"
                + "\"Destination\":{\"System\":" + SYSTEM + ",\"Body\":5,\"Name\":\"" + name + "\"}}";
    }
}
