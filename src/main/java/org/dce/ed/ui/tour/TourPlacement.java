package org.dce.ed.ui.tour;

import java.awt.Point;
import java.awt.Dimension;
import java.awt.Rectangle;
import java.util.List;

/** Finds a place for the card where it is on the screen and hides none of the parts it talks about. */
final class TourPlacement {

    private static final int GAP = 12;

    private TourPlacement() {
    }

    /** All in screen coordinates. {@code keepClear} are the highlighted parts. */
    static Point place(Rectangle host, Rectangle screen, Dimension card, List<Rectangle> keepClear) {
        Rectangle clear = null;
        for (Rectangle r : keepClear) {
            clear = clear == null ? new Rectangle(r) : clear.union(r);
        }
        int below = clear == null ? host.y + GAP : clear.y + clear.height + GAP;
        int above = clear == null ? host.y + GAP : clear.y - GAP - card.height;
        int middle = host.x + (host.width - card.width) / 2;
        Point[] choices = {
                new Point(host.x + host.width + GAP, host.y),
                new Point(host.x - GAP - card.width, host.y),
                new Point(middle, below),
                new Point(middle, above) };
        Point best = null;
        for (int i = 0; i < choices.length; i++) {
            Point p = choices[i];
            boolean beside = i < 2;
            // Beside the window it has to fit as it is; over the window it can be pushed onto the screen.
            Rectangle r = new Rectangle(beside ? p.x : clamp(p.x, screen.x, screen.x + screen.width - card.width),
                    clamp(p.y, screen.y, screen.y + screen.height - card.height), card.width, card.height);
            if (screen.contains(r) && keepClear.stream().noneMatch(r::intersects)) {
                return r.getLocation();
            }
            if (!beside && best == null) {
                best = r.getLocation();
            }
        }
        return best;
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
