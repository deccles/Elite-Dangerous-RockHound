package org.dce.ed.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Font;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.dce.ed.edsm.SystemStationsResponse;
import org.dce.ed.exec.SystemStations.Station;
import org.dce.ed.state.BodyInfo;
import org.junit.jupiter.api.Test;

import com.google.gson.Gson;

class SystemStationsTest {

    private static final String S = "Nyeajaae AI-V c5-31";

    /** As EDSM answers: building sites have no type, and some stations no body. */
    private static SystemStationsResponse answer() {
        return new Gson().fromJson("{'id':1,'name':'" + S + "','stations':["
                + station("Woelfel Enterprise", "'Outpost'", "A 1")
                + station("Orbital Construction Site: Andreas Gateway", "null", "A 4 a")
                + station("Alexanderiii Depot", "'Outpost'", null)
                + station("Some Farm", "'Odyssey Settlement'", "A 4")
                + station("Chakraborty Nook", "'Planetary Outpost'", "A 4")
                + station("Andreas Gateway", "'Coriolis Starport'", "A 4 a")
                + station("Etienam Anchor", "'Planetary Outpost'", "A 4 a")
                + station("JFZ-93T", "'Fleet Carrier'", null)
                + "{'name':'Rescue Ship','type':'Mega ship','body':null}]}", SystemStationsResponse.class);
    }

    private static String station(String name, String type, String body) {
        return "{'name':'" + name + "','type':" + type + ",'body':"
                + (body == null ? "null" : "{'id':1,'name':'" + S + " " + body + "','latitude':1.5}") + "},";
    }

    private static BodyInfo body(int id, String name) {
        BodyInfo b = new BodyInfo();
        b.setBodyId(id);
        b.setBodyName(S + " " + name);
        return b;
    }

    @Test
    void stationsAreShownAtTheirBody_withoutCarriersOrBuildingSites() {
        List<Station> stations = SystemStations.of(answer());
        assertEquals(6, stations.size());
        List<PickItem> list = BodyPickList.of(S, List.of(body(1, "A"), body(2, "A 1"), body(3, "A 4"),
                body(4, "A 4 a")), stations);
        assertEquals(List.of(), list.get(0).stations());
        assertEquals(List.of(new Station("Woelfel Enterprise", false, S + " A 1")), list.get(1).stations());
        PickItem planet = list.get(2);
        assertEquals(List.of("Chakraborty Nook", "Some Farm"), planet.stations().stream().map(Station::name).toList());
        assertEquals(List.of(new Station("Alexanderiii Depot", false, "")), BodyPickList.unplaced(list, stations));

        Font font = new Font(Font.DIALOG, Font.PLAIN, 14);
        assertEquals(List.of(new StationMarks.Part(false, "1"), new StationMarks.Part(true, "3")),
                StationMarks.counted(planet.allStations(), font, null).parts());
        assertEquals(List.of(new StationMarks.Part(true, "Chakraborty Nook +1")),
                StationMarks.named(planet.stations(), font).parts());
        assertEquals(List.of(new StationMarks.Part(false, "Andreas Gateway"),
                new StationMarks.Part(true, "Etienam Anchor")),
                StationMarks.named(planet.more().get(0).stations(), font).parts());
    }

    private static BodyInfo body(int id, String name, double distance) {
        BodyInfo b = body(id, name);
        b.setDistanceLs(distance);
        if (name.length() == 1) {
            b.setStarType("K");
        }
        return b;
    }

    private static Station far(String name, Double distance) {
        return new Station(name, false, "", distance);
    }

    @Test
    void aStationWithoutABody_isPutAtTheOnlyOneAsFarFromTheStar() {
        List<BodyInfo> bodies = List.of(body(1, "A", 0), body(2, "A 1", 22.7), body(3, "A 4", 118.45),
                body(4, "A 4 a", 118.2), body(5, "A 6", 389.7), body(6, "A 7", 388.8), body(7, "A 8", 680),
                body(8, "A 9", 1942.2), body(9, "A 9 a", 1942.9), body(10, "A 9 b", 1942.9), body(11, "A 2", 0),
                body(12, "B", Double.NaN), body(13, "A 3", Double.NaN));
        List<Station> placed = BodyPickList.place(S, bodies, List.of(
                far("L'Herbier Sanctuary", 680.011186), far("Anthony City", 118.516417), far("Between", 389.2),
                far("Outer", 1942.0), far("Nowhere", 250.0), far("No distance", null), far("By the star", 0.4),
                new Station("Known", true, S + " A 1", 680.0)));

        assertEquals(List.of(S + " A 8", "", "", "", "", "", S + " A", S + " A 1"),
                placed.stream().map(Station::body).toList());
        assertEquals(List.of("", "A 4 or A 4 a", "A 6 or A 7", "A 9 or its moons", "", "", "", ""),
                placed.stream().map(Station::maybe).toList());

        List<PickItem> list = BodyPickList.of(S, bodies, placed);
        PickItem planet = PickItem.find(list, S + " A 4");
        assertEquals(List.of("A 4 a", "A 4 or A 4 a"), planet.more().stream().map(PickItem::label).toList());
        assertEquals(S + " A 4 / Anthony City", planet.more().get(1).value());
        assertEquals(List.of("Anthony City"), planet.allStations().stream().map(Station::name).toList());
        // It can be at either of two planets, so it is listed below both.
        for (String p : List.of(" A 6", " A 7")) {
            assertEquals(S + " A 6 / " + S + " A 7 / Between", PickItem.find(list, S + p).more().get(0).value());
        }
        assertEquals(List.of("Nowhere", "No distance"),
                BodyPickList.unplaced(list, placed).stream().map(Station::name).toList());
    }

    @Test
    void theJournalKnowsBetterThanEdsm_whatIsInOrbit() {
        StationSignals signals = new StationSignals();
        for (String line : List.of(
                "{'event':'FSSSignalDiscovered','SystemAddress':8599363360818,'SignalName':'Anthony City','SignalType':'Outpost'}",
                "{'event':'FSSSignalDiscovered','SystemAddress':8599363360818,'SignalName':'A Depot','SignalType':'Installation'}",
                "{'event':'FSSSignalDiscovered','SystemAddress':8599363360818}", "{'event':'Docked'}", "{}")) {
            signals.observe(new Gson().fromJson(line, com.google.gson.JsonObject.class));
        }
        List<Station> edsm = List.of(new Station("Anthony City", true, "", 118.5), new Station("A Depot", true, ""),
                new Station("Etienam Anchor", true, S + " A 4 a"));
        assertEquals(List.of(false, true, true),
                signals.corrected(8599363360818L, edsm).stream().map(Station::ground).toList());
        assertEquals(edsm, signals.corrected(5L, edsm)); // the same name in another system
    }

    @Test
    void aSystemUnknownToEdsm_hasNoStations() {
        assertEquals(List.of(), SystemStations.of(new Gson().fromJson("{}", SystemStationsResponse.class)));
        assertEquals(List.of(), SystemStations.of(null));
    }

    @Test
    void aFailureIsTold_untilEdsmAnswers_andThenForgetsNothing() {
        boolean[] down = { true };
        SystemStations s = new SystemStations(system -> {
            if (down[0]) {
                throw new java.io.IOException("503");
            }
            return answer();
        });
        assertEquals(SystemStations.Known.NOTHING, s.known(S));
        assertTrue(s.ask(S));
        assertTrue(s.known(S).failed());
        down[0] = false;
        assertTrue(s.ask(S));
        assertFalse(s.known(S).failed());
        assertEquals(6, s.known(S.toUpperCase()).stations().size());
        down[0] = true;
        assertFalse(s.ask(S));
        assertEquals(6, s.known(S).stations().size());
    }

    @Test
    void edsmIsAskedInTheBackground() throws Exception {
        SystemStations s = new SystemStations(system -> answer());
        CountDownLatch changed = new CountDownLatch(1);
        s.refresh(S, changed::countDown);
        assertTrue(changed.await(10, TimeUnit.SECONDS));
        assertEquals(6, s.known(S).stations().size());
    }
}
