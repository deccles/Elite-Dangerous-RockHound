package org.dce.ed.route;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

class UnknownSystemHopTest {

    /** Spansh's suggestions for "Lysoosms KH-T c4-" (shortened); it has no c4-6. */
    private static final String SUGGESTIONS = "{\"min_max\":["
            + "{\"id64\":26996663836,\"name\":\"Lysoosms KH-V e2-6\",\"x\":-3247.1,\"y\":567.3,\"z\":7119.2},"
            + "{\"id64\":902782359594,\"name\":\"Lysoosms KH-T c4-3\",\"x\":-3386.5,\"y\":417.8,\"z\":6834.0},"
            + "{\"id64\":2002293987370,\"name\":\"Lysoosms KH-T c4-7\",\"x\":-3409.8,\"y\":424.9,\"z\":6833.1}]}";

    @Test
    void aSystemsCube_isTheNameUpToItsNumber() {
        assertEquals("Lysoosms KH-T c4-", UnknownSystemHop.cube("Lysoosms KH-T c4-6"));
        assertEquals("Hypoe Flyi AB-C d", UnknownSystemHop.cube("Hypoe Flyi AB-C d12"));
        assertNull(UnknownSystemHop.cube("Sol"));
        assertNull(UnknownSystemHop.cube("Nyeajaae"));
    }

    @Test
    void aKnownSystemInTheSameCube_isTheWayThere() {
        JsonObject near = UnknownSystemHop.neighbour(SUGGESTIONS, "Lysoosms KH-T c4-6");
        assertEquals("Lysoosms KH-T c4-3", near.get("name").getAsString());
        assertNull(UnknownSystemHop.neighbour(SUGGESTIONS, "Lysoosms KH-X c4-6"));
        assertNull(UnknownSystemHop.neighbour("{\"min_max\":[]}", "Lysoosms KH-T c4-6"));
    }

    @Test
    void theUnknownSystem_isTheRoutesLastJump() {
        JsonObject root = JsonParser.parseString("{\"result\":{\"jumps\":["
                + "{\"name\":\"Nyeajaae AI-V c5-31\",\"id64\":1,\"x\":0,\"y\":0,\"z\":0},"
                + "{\"name\":\"Lysoosms KH-T c4-3\",\"id64\":902782359594,\"x\":0,\"y\":0,\"z\":400}]}}")
                .getAsJsonObject();
        UnknownSystemHop.appendJump(root, "Lysoosms KH-T c4-6 ");
        List<RouteEntry> route = RouteNavRouteJson.parseSpanshFleetCarrierRouteFromJson(root);
        assertEquals(3, route.size());
        assertEquals("Lysoosms KH-T c4-6", route.get(2).systemName);
        assertNull(route.get(2).distanceLy);
        assertEquals(400.0, route.get(1).distanceLy, 1e-9);

        List<RouteEntry> one = RouteNavRouteJson.parseSpanshFleetCarrierRouteFromJson(
                UnknownSystemHop.oneJump("Lysoosms KH-T c4-7", 2002293987370L, "Lysoosms KH-T c4-6"));
        assertEquals(List.of("Lysoosms KH-T c4-7", "Lysoosms KH-T c4-6"),
                one.stream().map(e -> e.systemName).toList());
    }
}
