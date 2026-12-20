package org.dce.ed.exec;

import java.awt.BasicStroke;
import java.awt.Component;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.util.ArrayList;
import java.util.List;

import javax.swing.Icon;
import javax.swing.JLabel;

import org.dce.ed.exec.SystemStations.Station;
import org.dce.ed.ui.EdoUi;

/**
 * The stations of a row, drawn after its label: a ring before those in orbit, a dome on a line before those on the
 * ground. Drawn because not every font has such signs.
 */
final class StationMarks implements Icon {

    /** Names shown of each kind; the rest are counted. Settlements on the ground can be many. */
    private static final int ORBITAL_NAMES = 2;
    private static final int GROUND_NAMES = 1;

    /** @param ground which sign comes before the text */
    record Part(boolean ground, String text) {
    }

    private final List<Part> parts;
    private final Font font;
    private final FontMetrics metrics;
    private final Icon after;

    private StationMarks(List<Part> parts, Font font, Icon after) {
        this.parts = List.copyOf(parts);
        this.font = font;
        this.metrics = new JLabel().getFontMetrics(font);
        this.after = after;
    }

    static StationMarks named(List<Station> stations, Font font) {
        List<Part> parts = new ArrayList<>();
        for (boolean ground : new boolean[] { false, true }) {
            List<String> names = names(stations, ground);
            int shown = Math.min(names.size(), ground ? GROUND_NAMES : ORBITAL_NAMES);
            if (shown > 0) {
                parts.add(new Part(ground, String.join(", ", names.subList(0, shown))
                        + (names.size() > shown ? " +" + (names.size() - shown) : "")));
            }
        }
        return new StationMarks(parts, font, null);
    }

    /** One station and the bodies it can be at. */
    static StationMarks maybe(Station s, Font font) {
        return new StationMarks(List.of(new Part(s.ground(), s.name() + ": " + s.maybe())), font, null);
    }

    /** Only how many there are of each kind. */
    static StationMarks counted(List<Station> stations, Font font, Icon after) {
        List<Part> parts = new ArrayList<>();
        for (boolean ground : new boolean[] { false, true }) {
            int n = names(stations, ground).size();
            if (n > 0) {
                parts.add(new Part(ground, String.valueOf(n)));
            }
        }
        return new StationMarks(parts, font, after);
    }

    static StationMarks legend(Font font) {
        return new StationMarks(List.of(new Part(false, "in orbit"), new Part(true, "on the ground")), font, null);
    }

    private static List<String> names(List<Station> stations, boolean ground) {
        return stations.stream().filter(s -> s.ground() == ground).map(Station::name).toList();
    }

    List<Part> parts() {
        return parts;
    }

    private int sign() {
        return Math.max(8, font.getSize() * 2 / 3);
    }

    private int space() {
        return Math.max(4, font.getSize() / 3);
    }

    @Override
    public int getIconWidth() {
        int w = after == null ? 0 : after.getIconWidth();
        for (Part p : parts) {
            w += sign() + 3 * space() + metrics.stringWidth(p.text());
        }
        return w;
    }

    @Override
    public int getIconHeight() {
        return metrics.getAscent();
    }

    @Override
    public void paintIcon(Component c, Graphics g, int x, int y) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g2.setColor(EdoUi.User.MAIN_TEXT);
        g2.setFont(font);
        g2.setStroke(new BasicStroke(1.6f));
        int s = sign();
        int h = getIconHeight();
        int baseline = y + h - (metrics.getHeight() - h) / 2 - 1;
        int top = baseline - h * 3 / 8 - s / 2; // level with the middle of the capitals
        int at = x;
        for (Part p : parts) {
            if (p.ground()) {
                int floor = top + s * 4 / 5;
                g2.fillArc(at + s / 8, floor - s * 5 / 8, s * 3 / 4, s * 5 / 4, 0, 180);
                g2.drawLine(at, floor, at + s - 1, floor);
            } else {
                int dot = Math.max(2, s / 4);
                g2.drawOval(at + 1, top + 1, s - 3, s - 3);
                g2.fillOval(at + (s - 1 - dot) / 2, top + (s - 1 - dot) / 2, dot, dot);
            }
            at += s + space();
            g2.drawString(p.text(), at, baseline);
            at += metrics.stringWidth(p.text()) + 2 * space();
        }
        if (after != null) {
            after.paintIcon(c, g2, at, top + (s - after.getIconHeight()) / 2);
        }
        g2.dispose();
    }
}
