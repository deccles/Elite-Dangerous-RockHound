package org.dce.ed.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.fail;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.dce.ed.state.BodyInfo;
import org.junit.jupiter.api.Test;

class BodyTopologyMemoTest {

    private static BodyInfo body(int id, String name) {
        BodyInfo b = new BodyInfo();
        b.setBodyId(id);
        b.setBodyName(name);
        return b;
    }

    @Test
    void answerIsKeptUntilTheBodiesChange() {
        Map<Integer, BodyInfo> bodies = new HashMap<>(Map.of(1, body(1, "S A"), 2, body(2, "S B")));
        BodyTopologyMemo memo = BodyTopologyMemo.forBodies(bodies);
        assertEquals("x", memo.answer("q", () -> "x"));
        assertEquals("x", BodyTopologyMemo.forBodies(bodies).answer("q", () -> fail("asked twice")));

        bodies.put(3, body(3, "S C"));
        BodyTopologyMemo added = BodyTopologyMemo.forBodies(bodies);
        assertNotSame(memo, added);

        bodies.get(3).setDistanceLs(12.0);
        assertNotSame(added, BodyTopologyMemo.forBodies(bodies), "body edited in place");
    }

    @Test
    void writingTheSameValueKeepsTheAnswer() {
        Map<Integer, BodyInfo> bodies = new HashMap<>(Map.of(1, body(1, "S A")));
        bodies.get(1).setDistanceLs(12.0);
        BodyTopologyMemo memo = BodyTopologyMemo.forBodies(bodies);
        bodies.get(1).setDistanceLs(12.0);
        assertSame(memo, BodyTopologyMemo.forBodies(bodies));
    }

    @Test
    void replacingABodyUnderTheSameIdDropsTheAnswer() {
        Map<Integer, BodyInfo> bodies = new HashMap<>(Map.of(1, body(1, "S A")));
        BodyInfo other = body(1, "S A");
        BodyTopologyMemo memo = BodyTopologyMemo.forBodies(bodies);
        bodies.put(1, other);
        assertNotSame(memo, BodyTopologyMemo.forBodies(bodies));
    }

    /** Fields {@link SystemOrbitGeometry} reads; a setter that forgets to report a change would leave the map stale. */
    @Test
    void everyFieldGeometryReadsReportsChanges() throws Exception {
        for (String field : List.of("ImmediateParentBodyId", "JournalParentRefs", "AtmoOrType", "Atmosphere",
                "BodyId", "BodyName", "BodyShortName", "DistanceLs", "PlanetClass", "StarSystem", "StarType",
                "ScanBarycentreRow", "ParentStar", "ParentStarBodyId", "OrbitalPeriod", "SemiMajorAxisM",
                "Eccentricity", "OrbitalInclination", "Periapsis", "AscendingNode", "MeanAnomaly",
                "OrbitalEpochMillis")) {
            Method setter = null;
            for (Method m : BodyInfo.class.getMethods()) {
                if (m.getName().equals("set" + field) && m.getParameterCount() == 1) {
                    setter = m;
                }
            }
            Class<?> type = setter.getParameterTypes()[0];
            Object value = type == int.class ? Integer.valueOf(77)
                    : type == boolean.class ? Boolean.TRUE
                    : type == double.class || type == Double.class ? Double.valueOf(0.25)
                    : type == Long.class ? Long.valueOf(77L)
                    : type == List.class ? List.of("Null:7")
                    : "changed";
            long before = BodyInfo.layoutRevision();
            setter.invoke(new BodyInfo(), value);
            assertNotEquals(before, BodyInfo.layoutRevision(), field);
        }
    }
}
