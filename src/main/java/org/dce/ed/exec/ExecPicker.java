package org.dce.ed.exec;

import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridLayout;
import java.awt.MouseInfo;
import java.awt.Point;
import java.awt.PointerInfo;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import javax.swing.BorderFactory;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JWindow;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

import org.dce.ed.OverlayPreferences;
import org.dce.ed.ui.EdoUi;
import org.dce.ed.ui.HoverClickPoller;

/**
 * The list beside a script's button, of bodies or ships. It is a window of its own that never takes the focus, so it can be
 * clicked while the overlay itself lets clicks through to the game; resting the pointer on a row works there too.
 */
final class ExecPicker {

    /** What is listed: {@code first} above {@code items}, or the text {@code empty} when there are no items. */
    record Choices(List<PickItem> first, List<PickItem> items, String empty) {
    }

    /** Picking starts a script, so resting on a row takes longer than on an ordinary button. */
    static final int PICK_HOVER_MS = 900;
    private static final int OPEN_MORE_HOVER_MS = 250;
    private static final int LEAVE_MS = 700;
    private static final int POLL_MS = 100;
    private static final int MAX_ROWS = 16;

    private static ExecPicker open;

    private final JButton anchor;
    private final Consumer<String> onPick;
    private final BooleanSupplier hoverEnabled;
    private final List<JButton> rows = new ArrayList<>();
    private final JPanel innerSide = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
    private List<PickItem> shown = List.of();
    private JWindow window;
    private Timer leaveTimer;
    private long outsideSince = -1L;

    ExecPicker(JButton anchor, Consumer<String> onPick, BooleanSupplier hoverEnabled) {
        this.anchor = anchor;
        this.onPick = onPick;
        this.hoverEnabled = hoverEnabled;
    }

    /** Opens the list under {@code anchor}, or closes it when it is open there. */
    static void toggle(JButton anchor, Supplier<Choices> choices, Consumer<String> onPick,
            BooleanSupplier hoverEnabled) {
        ExecPicker was = open;
        if (was != null) {
            was.close();
            if (was.anchor == anchor) {
                return;
            }
        }
        if (anchor.isShowing()) {
            open = new ExecPicker(anchor, onPick, hoverEnabled);
            open.show(choices.get());
        }
    }

    private void show(Choices choices) {
        window = new JWindow(SwingUtilities.getWindowAncestor(anchor));
        window.setFocusableWindowState(false);
        window.setAlwaysOnTop(true);
        window.setContentPane(content(choices));
        window.pack();
        Rectangle screen = anchor.getGraphicsConfiguration().getBounds();
        // A list that opens another beside it starts at the button, so that the first one never moves.
        boolean centred = shown.stream().allMatch(i -> i.more().isEmpty());
        window.setLocation(place(new Rectangle(anchor.getLocationOnScreen(), anchor.getSize()), largest(), screen,
                centred));
        window.setVisible(true);
        leaveTimer = new Timer(POLL_MS, e -> closeWhenLeft());
        leaveTimer.start();
    }

    /** Below the button, or above where there is no room; {@code size} allows for the inner rows, so it never moves. */
    static Point place(Rectangle anchor, Dimension size, Rectangle screen, boolean centred) {
        int wanted = centred ? anchor.x + (anchor.width - size.width) / 2 : anchor.x;
        int x = Math.max(screen.x, Math.min(wanted, screen.x + screen.width - size.width));
        int y = anchor.y + anchor.height;
        if (y + size.height > screen.y + screen.height) {
            y = anchor.y - size.height >= screen.y ? anchor.y - size.height
                    : Math.max(screen.y, screen.y + screen.height - size.height);
        }
        return new Point(x, y);
    }

    private void close() {
        if (open == this) {
            open = null;
        }
        if (leaveTimer != null) {
            leaveTimer.stop();
        }
        rows.forEach(HoverClickPoller::unregister);
        rows.clear();
        if (window != null) {
            window.dispose();
        }
    }

    private void closeWhenLeft() {
        if (!anchor.isShowing()) {
            close();
            return;
        }
        PointerInfo pointer = MouseInfo.getPointerInfo();
        Point p = pointer == null ? null : pointer.getLocation();
        boolean inside = p != null && (window.getBounds().contains(p)
                || ExecOverlayButtonSupport.containsScreenPoint(anchor, p));
        long now = System.currentTimeMillis();
        if (inside) {
            outsideSince = -1L;
        } else if (outsideSince < 0L) {
            outsideSince = now;
        } else if (now - outsideSince >= LEAVE_MS) {
            close();
        }
    }

    private Dimension largest() {
        Dimension now = window.getPreferredSize();
        int width = now.width;
        int height = now.height;
        for (PickItem item : shown) {
            if (!item.more().isEmpty()) {
                Dimension d = columns(innerRows(item), false).getPreferredSize();
                width = Math.max(width, now.width + d.width + 1);
                height = Math.max(height, d.height + 2);
            }
        }
        return new Dimension(width, height);
    }

    JPanel content(Choices c) {
        shown = c.items();
        JPanel all = new JPanel(new BorderLayout());
        all.setBackground(EdoUi.Internal.HIT_PLATE_BG);
        all.setBorder(BorderFactory.createLineBorder(EdoUi.User.MAIN_TEXT));
        innerSide.setBackground(EdoUi.Internal.HIT_PLATE_BG);
        if (shown.isEmpty()) {
            JLabel none = new JLabel(c.empty());
            none.setFont(OverlayPreferences.getUiFont());
            none.setForeground(EdoUi.User.MAIN_TEXT);
            none.setBorder(BorderFactory.createEmptyBorder(4, 8, 4, 8));
            all.add(none);
            return all;
        }
        List<Row> list = new ArrayList<>();
        for (PickItem i : c.first()) {
            list.add(new Row(i, false));
        }
        for (PickItem i : shown) {
            list.add(new Row(i, !i.more().isEmpty()));
        }
        all.add(columns(list, true), BorderLayout.WEST);
        all.add(innerSide, BorderLayout.CENTER);
        return all;
    }

    private record Row(PickItem item, boolean opensMore) {
    }

    private static List<Row> innerRows(PickItem item) {
        List<Row> list = new ArrayList<>();
        list.add(new Row(item, false));
        for (PickItem inner : item.more()) {
            list.add(new Row(inner, false));
        }
        return list;
    }

    /** @param live false only to measure */
    private JPanel columns(List<Row> list, boolean live) {
        JPanel all = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        all.setBackground(EdoUi.Internal.HIT_PLATE_BG);
        int perColumn = Math.min(MAX_ROWS, list.size());
        for (int from = 0; from < list.size(); from += perColumn) {
            JPanel column = new JPanel(new GridLayout(perColumn, 1));
            column.setBackground(EdoUi.Internal.HIT_PLATE_BG);
            for (Row row : list.subList(from, Math.min(list.size(), from + perColumn))) {
                column.add(row.item().value() == null ? note(row.item().label()) : button(row, live));
            }
            all.add(column);
        }
        return all;
    }

    private static JLabel note(String text) {
        JLabel l = new JLabel(text);
        l.setFont(OverlayPreferences.getUiFont());
        l.setForeground(EdoUi.Internal.OUTLINE_IDLE);
        l.setBorder(BorderFactory.createEmptyBorder(3, 8, 3, 8));
        return l;
    }

    private JButton button(Row row, boolean live) {
        Font font = OverlayPreferences.getUiFont();
        JButton b = new JButton(row.item().label());
        b.setFont(font);
        b.setForeground(EdoUi.User.MAIN_TEXT);
        b.setBackground(EdoUi.Internal.HIT_PLATE_BG);
        b.setFocusable(false);
        b.setBorder(BorderFactory.createEmptyBorder(3, 8, 3, 8));
        b.setContentAreaFilled(false);
        b.setOpaque(true);
        b.setHorizontalAlignment(SwingConstants.LEFT);
        b.setHorizontalTextPosition(SwingConstants.LEFT);
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        if (row.opensMore()) {
            b.setIcon(new Arrow(false, font));
        }
        if (!live) {
            return b;
        }
        b.getModel().addChangeListener(e -> b.setBackground(
                b.getModel().isRollover() ? highlight() : EdoUi.Internal.HIT_PLATE_BG));
        b.addActionListener(e -> {
            if (row.opensMore()) {
                showMore(row.item());
            } else {
                close();
                onPick.accept(row.item().value());
            }
        });
        rows.add(b);
        HoverClickPoller.register(b, row.opensMore() ? OPEN_MORE_HOVER_MS : PICK_HOVER_MS, b::doClick,
                hoverEnabled);
        return b;
    }

    /** Behind the row under the pointer: a third of the way from the plate to the text colour. */
    private static Color highlight() {
        Color bg = EdoUi.Internal.HIT_PLATE_BG;
        Color ink = EdoUi.User.MAIN_TEXT;
        return new Color((2 * bg.getRed() + ink.getRed()) / 3, (2 * bg.getGreen() + ink.getGreen()) / 3,
                (2 * bg.getBlue() + ink.getBlue()) / 3);
    }

    void showMore(PickItem item) {
        for (JButton old : buttonsIn(innerSide)) {
            HoverClickPoller.unregister(old);
            rows.remove(old);
        }
        innerSide.removeAll();
        innerSide.setBorder(BorderFactory.createMatteBorder(0, 1, 0, 0, EdoUi.User.MAIN_TEXT));
        innerSide.add(columns(innerRows(item), true));
        if (window != null) {
            window.pack();
            window.repaint();
        }
    }

    static List<JButton> buttonsIn(Container root) {
        List<JButton> out = new ArrayList<>();
        for (Component c : root.getComponents()) {
            if (c instanceof JButton b) {
                out.add(b);
            } else if (c instanceof Container inner) {
                out.addAll(buttonsIn(inner));
            }
        }
        return out;
    }

    /** A small chevron, drawn because not every font has one. */
    record Arrow(boolean down, Font font) implements Icon {

        private int size() {
            return Math.max(6, font.getSize() / 2);
        }

        @Override
        public int getIconWidth() {
            return size();
        }

        @Override
        public int getIconHeight() {
            return size();
        }

        @Override
        public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(c.isEnabled() ? EdoUi.User.MAIN_TEXT : EdoUi.Internal.OUTLINE_IDLE);
            g2.setStroke(new BasicStroke(2f));
            int s = size() - 1;
            if (down) {
                g2.drawPolyline(new int[] { x, x + s / 2, x + s },
                        new int[] { y + s / 4, y + s * 3 / 4, y + s / 4 }, 3);
            } else {
                g2.drawPolyline(new int[] { x + s / 4, x + s * 3 / 4, x + s / 4 },
                        new int[] { y, y + s / 2, y + s }, 3);
            }
            g2.dispose();
        }
    }
}
