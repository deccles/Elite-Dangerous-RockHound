package org.dce.ed.exec;

import java.util.ArrayList;
import java.util.List;

import org.dce.ed.exec.SystemStations.Station;

/**
 * A row of the list beside a script's button.
 *
 * @param label    shown
 * @param value    passed to the script, or null for a row that only tells something
 * @param more     rows that this one opens, such as a planet's moons
 * @param stations those at this body, shown after the label
 */
public record PickItem(String label, String value, List<PickItem> more, List<Station> stations) {

    public PickItem(String label, String value, List<PickItem> more) {
        this(label, value, more, List.of());
    }

    /** The stations here and at the rows this one opens. */
    List<Station> allStations() {
        List<Station> all = new ArrayList<>(stations);
        more.forEach(m -> all.addAll(m.allStations()));
        return all;
    }

    /** The item for {@code value} at any level, or null. */
    static PickItem find(List<PickItem> items, String value) {
        for (PickItem i : items) {
            if (i.value().equalsIgnoreCase(value)) {
                return i;
            }
            PickItem inner = find(i.more(), value);
            if (inner != null) {
                return inner;
            }
        }
        return null;
    }
}
