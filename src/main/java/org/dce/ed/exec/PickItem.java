package org.dce.ed.exec;

import java.util.List;

/**
 * A row of the list beside a script's button.
 *
 * @param label shown
 * @param value passed to the script, or null for a row that only tells something
 * @param more  rows that this one opens, such as a planet's moons
 */
public record PickItem(String label, String value, List<PickItem> more) {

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
