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
