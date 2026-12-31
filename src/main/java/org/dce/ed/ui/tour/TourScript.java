package org.dce.ed.ui.tour;

import java.util.ArrayList;
import java.util.List;

import org.dce.ed.ui.tabdock.OverlayTabId;
import org.dce.ed.ui.tour.TourStep.Part;
import org.dce.ed.ui.tour.TourStep.Target;

/** Decides what the tour says. No Swing here: everything it needs to know comes in {@link Facts}. */
final class TourScript {

    /** How the main window is running now. */
    enum WindowMode {
        /** Ordinary window with a Windows title bar. */
        WINDOW,
        /** See-through overlay that takes clicks on some or all of its area. */
        OVERLAY,
        /** See-through overlay that hands clicks to the game; tabs open when the pointer rests on them. */
        OVERLAY_FULL_PASS_THROUGH
    }

    /**
     * @param mainTabs     shown tabs in the main window, in strip order
     * @param floatingTabs shown tabs in windows of their own
     * @param modeKey      key that switches between window and overlay, or null
     * @param nextTabKey   key that opens the next tab, or null
     */
    record Facts(List<OverlayTabId> mainTabs, List<OverlayTabId> floatingTabs, WindowMode mode,
            String modeKey, String nextTabKey, boolean systemMap) {

        Facts {
            mainTabs = List.copyOf(mainTabs);
            floatingTabs = List.copyOf(floatingTabs);
        }

        boolean shows(OverlayTabId id) {
            return mainTabs.contains(id) || floatingTabs.contains(id);
        }
    }

    private static final List<OverlayTabId> OWN_STEP =
            List.of(OverlayTabId.ROUTE, OverlayTabId.SYSTEM, OverlayTabId.BIOLOGY);

    private TourScript() {
    }

    static List<TourStep> steps(Facts f) {
        List<TourStep> steps = new ArrayList<>();
        // Every tab can be in a window of its own: the empty main strip is still where they come back to.
        List<Target> strip = List.of(new Target(Part.TAB_STRIP, null));

        steps.add(new TourStep("tabs", "Your tabs", openTabText(f)
                + " Drag a tab left or right along this strip to change the order.", strip));

        List<Target> example = f.mainTabs().isEmpty() ? strip : List.of(Target.tab(f.mainTabs().get(0).cardName()));
        steps.add(new TourStep("pull-out", "Give a tab its own window",
                "Drag a tab off the strip and let go. It opens in a window of its own that you can move and resize.",
                example));

        steps.add(new TourStep("put-back", "Put it back",
                "Drag the tab back onto this strip, or click the X on its window. "
                        + "RockHound remembers where you leave your tabs.", strip));

        if (f.shows(OverlayTabId.ROUTE)) {
            steps.add(tabStep(OverlayTabId.ROUTE, "Plot a route in the game and it is listed here, jump by jump. "
                    + "Green pumps mark stars you can refuel from."));
        }
        if (f.shows(OverlayTabId.SYSTEM)) {
            steps.add(tabStep(OverlayTabId.SYSTEM,
                    "Lists the bodies you have found in this system, with their distance, scan value and signs of life."
                            + (f.systemMap() ? " The map of the system is below the list." : "")));
        }
        if (f.shows(OverlayTabId.BIOLOGY)) {
            steps.add(tabStep(OverlayTabId.BIOLOGY,
                    "Near a planet with life, this shows what each species is worth and how many samples you have. "
                            + "The map marks your samples and your ship."));
        }

        List<Target> others = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        for (OverlayTabId id : OverlayTabId.values()) {
            if (OWN_STEP.contains(id) || !f.shows(id)) {
                continue;
            }
            others.add(Target.tab(id.cardName()));
            text.append(text.isEmpty() ? "" : "\n").append(id.label()).append(": ").append(summary(id));
        }
        if (!others.isEmpty()) {
            steps.add(new TourStep("more-tabs", others.size() == 1 ? "One more tab" : "The other tabs",
                    text.toString(), others));
        }

        steps.add(new TourStep("window", "Window and settings", windowText(f),
                List.of(new Target(Part.MOUSE_BUTTON, null), new Target(Part.SETTINGS_BUTTON, null))));
        return List.copyOf(steps);
    }

    private static TourStep tabStep(OverlayTabId id, String text) {
        return new TourStep(id.cardName(), id.label(), text, List.of(Target.tab(id.cardName())));
    }

    private static String openTabText(Facts f) {
        String open = f.mode() == WindowMode.OVERLAY_FULL_PASS_THROUGH
                ? "Click a tab, or rest the pointer on it, to open it."
                : "Click a tab to open it.";
        return f.nextTabKey() == null ? open : open + " " + f.nextTabKey() + " opens the next one.";
    }

    private static String windowText(Facts f) {
        String text;
        if (f.mode() == WindowMode.WINDOW) {
            text = "The arrow button turns RockHound into a see-through overlay on top of the game."
                    + (f.modeKey() == null ? "" : " Press " + f.modeKey() + " to come back.");
        } else {
            text = "The arrow button chooses whether clicks stay in RockHound or go through to the game."
                    + (f.modeKey() == null ? "" : " Press " + f.modeKey() + " for an ordinary window.");
        }
        return text + "\nThe gear opens Preferences, where you can also hide tabs you don't use.";
    }

    private static String summary(OverlayTabId id) {
        return switch (id) {
            case MINING -> "what is in the asteroid you prospected";
            case MISSIONS -> "your delivery missions and a plan for them";
            case COMBAT -> "bounties and combat missions";
            case FLEET_CARRIER -> "plan long carrier trips";
            case ENGINEERING -> "upgrades and the materials for them";
            case CONTROL_PANEL -> "buttons for programs you set up";
            case ROUTE, SYSTEM, BIOLOGY -> "";
        };
    }
}
