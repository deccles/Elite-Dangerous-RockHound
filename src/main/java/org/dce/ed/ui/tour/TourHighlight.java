package org.dce.ed.ui.tour;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Container;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.util.ArrayList;
import java.util.List;

import javax.swing.JComponent;
import javax.swing.JLayeredPane;
import javax.swing.RootPaneContainer;
import javax.swing.SwingUtilities;

import org.dce.ed.ui.EdoUi;

/**
 * Frame drawn around the part of the window that a tour step is about. It takes no mouse events, so what it
 * surrounds keeps working, and it adds nothing to the clickable area of a pass-through window.
 */
final class TourHighlight extends JComponent {

    private static final long serialVersionUID = 1L;
    private static final int MARGIN = 5;

    TourHighlight() {
        setOpaque(false);
        setFocusable(false);
    }

    @Override
    public boolean contains(int x, int y) {
        return false;
    }

    /** Where a frame around the visible part of {@code target} goes, or null when none of it can be seen. */
    static Place placeFor(JComponent target) {
        Rectangle visible = target == null || !target.isShowing() ? new Rectangle() : target.getVisibleRect();
        if (visible.isEmpty() || !(SwingUtilities.getWindowAncestor(target) instanceof RootPaneContainer host)) {
            return null;
        }
        JLayeredPane layers = host.getLayeredPane();
        Rectangle r = SwingUtilities.convertRectangle(target, visible, layers);
        r.grow(MARGIN, MARGIN);
        return new Place(layers, r.intersection(new Rectangle(0, 0, layers.getWidth(), layers.getHeight())));
    }

    record Place(JLayeredPane layers, Rectangle bounds) {
    }

    /** One frame for parts that are next to each other. */
    static List<Place> merge(List<Place> places) {
        List<Place> merged = new ArrayList<>();
        for (Place p : places) {
            Place joined = p;
            for (int i = 0; i < merged.size(); i++) {
                Place m = merged.get(i);
                if (m.layers() == joined.layers() && m.bounds().intersects(joined.bounds())) {
                    joined = new Place(m.layers(), m.bounds().union(joined.bounds()));
                    merged.remove(i);
                    // The bigger frame can touch one that was apart from both.
                    i = -1;
                }
            }
            merged.add(joined);
        }
        return merged;
    }

    void show(Place place) {
        if (getParent() != place.layers()) {
            remove();
            place.layers().add(this, JLayeredPane.PALETTE_LAYER);
        }
        if (!place.bounds().equals(getBounds())) {
            setBounds(place.bounds());
        }
    }

    void remove() {
        Container parent = getParent();
        if (parent != null) {
            Rectangle was = getBounds();
            parent.remove(this);
            parent.repaint(was.x, was.y, was.width, was.height);
        }
    }

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            // Dark edge under a bright line: readable on the theme background and on the game alike.
            g2.setColor(Color.BLACK);
            g2.setStroke(new BasicStroke(5f));
            g2.drawRoundRect(2, 2, getWidth() - 5, getHeight() - 5, 10, 10);
            g2.setColor(color());
            g2.setStroke(new BasicStroke(3f));
            g2.drawRoundRect(2, 2, getWidth() - 5, getHeight() - 5, 10, 10);
        } finally {
            g2.dispose();
        }
    }

    /** Not the text color: tabs already have a border in that. */
    static Color color() {
        return EdoUi.User.SECONDARY_HIGHLIGHT;
    }
}
