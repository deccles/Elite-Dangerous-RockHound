package org.dce.ed.ui.tour;

import java.util.List;
import java.util.Objects;

/** One card of the tour: what it says, and which parts of the window it points at. */
record TourStep(String id, String title, String body, List<Target> targets) {

    enum Part {
        /** The strip that holds a tab; the main strip when the tab is null. */
        TAB_STRIP,
        /** The button of one tab. */
        TAB,
        /** The title-bar button with the arrow. */
        MOUSE_BUTTON,
        /** The title-bar gear. */
        SETTINGS_BUTTON
    }

    /** {@code card} is an {@code OverlayTabId} card name, or null for the parts that are not a tab. */
    record Target(Part part, String card) {

        static Target tab(String card) {
            return new Target(Part.TAB, card);
        }
    }

    TourStep {
        Objects.requireNonNull(id, "id");
        targets = List.copyOf(targets);
    }
}
