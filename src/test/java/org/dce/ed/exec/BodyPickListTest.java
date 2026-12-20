package org.dce.ed.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.ArrayList;
import java.util.List;

import org.dce.ed.state.BodyInfo;
import org.junit.jupiter.api.Test;

class BodyPickListTest {

    private static BodyInfo body(int id, int parent, double distance, String starType, String name) {
        BodyInfo b = new BodyInfo();
        b.setBodyId(id);
        b.setBodyName(name);
        b.setImmediateParentBodyId(parent);
        b.setDistanceLs(distance);
        b.setStarType(starType);
        return b;
    }

    private static List<String> labels(List<PickItem> items) {
        return items.stream().map(PickItem::label).toList();
    }

    @Test
    void numberedBodies_planetsInOrder_withTheirMoons() {
        String s = "Nyeajaae AI-V c5-31";
        List<BodyInfo> bodies = new ArrayList<>();
        int id = 1;
        for (String n : List.of(" B 1", " A 10", " A 4 a", " A", " A 2", " A 4 a a", " A 4", " B", " A 4 b", " AB 1",
                " A Belt Cluster 3", " A 4 A Ring", " A 7 a")) {
            bodies.add(body(id++, -1, 0, n.length() == 2 ? "K" : null, s + n));
        }
        BodyInfo barycentre = body(90, -1, 0, null, s + " A 8");
        barycentre.setScanBarycentreRow(true);
        bodies.add(barycentre);

        List<PickItem> list = BodyPickList.of(s, bodies);

        // A 7 a is listed by itself: its planet is not known.
        assertEquals(List.of("A", "A 2", "A 4", "A 7 a", "A 10", "AB 1", "B", "B 1"), labels(list));
        assertEquals(List.of("A 4 a", "A 4 a a", "A 4 b"), labels(list.get(2).more()));
        assertEquals(s + " A 4 a", list.get(2).more().get(0).value());
        assertEquals("A 4 b", PickItem.find(list, s + " a 4 B").label());
        assertNull(PickItem.find(list, "Unknown"));
    }

    @Test
    void namedBodies_byDistance_withTheirMoons() {
        List<PickItem> list = BodyPickList.of("Sol", List.of(body(7, 0, 760, null, "Mars"),
                body(4, 3, 499.1, null, "Moon"), body(0, -1, 0, "G", "Sol"), body(3, 0, 499, null, "Earth"),
                body(1, 0, 193, null, "Mercury")));
        assertEquals(List.of("Star", "Mercury", "Earth", "Mars"), labels(list));
        assertEquals("Sol", list.get(0).value());
        assertEquals(List.of("Moon"), labels(list.get(2).more()));
    }
}
