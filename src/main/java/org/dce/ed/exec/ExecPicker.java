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
import java.util.function.Function;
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
import org.dce.ed.exec.SystemStations.Station;
import org.dce.ed.ui.EdoUi;
import org.dce.ed.ui.HoverClickPoller;

/**
 * The list under a script's button, of bodies or ships. It is a window of its own that never takes the focus, so it can be
 * clicked while the overlay itself lets clicks through to the game; resting the pointer on a row works there too.
 */
final class ExecPicker {

    /**
     * What is listed: {@code first} above {@code items}, or above the text {@code empty} when there are no items.
     *
     * @param unplaced       stations that cannot be shown at a body, listed below
     * @param stationsFailed the stations are not known, which is told below
     */
    record Choices(List<PickItem> first, List<PickItem> items, String empty, List<Station> unplaced,
            boolean stationsFailed) {

        Choices(List<PickItem> first, List<PickItem> items, String empty) {
            this(first, items, empty, List.of(), false);
        }
    }

    /** Picking starts a script, so resting on a row takes longer than on an ordinary button. */
    static final int PICK_HOVER_MS = 900;
    private static final int OPEN_MORE_HOVER_MS = 250;
    private static final int LEAVE_MS = 700;
    private static final int POLL_MS = 100;
    private static final int MAX_ROWS = 16;
    private static final int MAX_UNPLACED = 6;
    /** Set on a button of the question once the pointer has been off it: it may have opened under the pointer. */
    private static final String ARMED = "edo.execPickerArmed";

    private static ExecPicker open;

    private final JButton anchor;
    private final Consumer<String> onPick;
    private final BooleanSupplier hoverEnabled;
    /** What to ask before a row's value is passed on, or null to ask nothing. */
    private final Function<PickItem, String> question;
    private final JPanel holder = new JPanel(new BorderLayout());
    private final List<JButton> answers = new ArrayList<>();
    private final List<JButton> rows = new ArrayList<>();
    private final JPanel innerSide = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
    private List<PickItem> shown = List.of();
    /** The item whose inner rows are shown, or null. */
    private PickItem opened;
    private JPanel outer;
    private JPanel foot;
    private JWindow window;
    private Timer leaveTimer;
    private long outsideSince = -1L;

    ExecPicker(JButton anchor, Consumer<String> onPick, BooleanSupplier hoverEnabled) {
        this(anchor, onPick, hoverEnabled, null);
    }

    ExecPicker(JButton anchor, Consumer<String> onPick, BooleanSupplier hoverEnabled,
            Function<PickItem, String> question) {
        this.anchor = anchor;
        this.onPick = onPick;
        this.hoverEnabled = hoverEnabled;
        this.question = question;
        holder.setBackground(EdoUi.Internal.HIT_PLATE_BG);
    }

    /** Opens the list under {@code anchor}, or closes it when it is open there. */
    static void toggle(JButton anchor, Supplier<Choices> choices, Consumer<String> onPick,
            BooleanSupplier hoverEnabled) {
        toggle(anchor, choices, onPick, hoverEnabled, null);
    }

    /** As above; {@code question} is asked before a pick is passed on, when it gives one. */
    static void toggle(JButton anchor, Supplier<Choices> choices, Consumer<String> onPick,
            BooleanSupplier hoverEnabled, Function<PickItem, String> question) {
        ExecPicker was = open;
        if (was != null) {
            was.close();
            if (was.anchor == anchor) {
                return;
            }
        }
        if (anchor.isShowing()) {
            open = new ExecPicker(anchor, onPick, hoverEnabled, question);
            open.show(open.content(choices.get()));
        }
    }

    /** Asks {@code text} under {@code anchor}; {@code yes} runs only when the answer is {@code yesLabel}. */
    static void confirm(JButton anchor, String text, String yesLabel, Runnable yes, BooleanSupplier hoverEnabled) {
        if (open != null) {
            open.close();
        }
        if (anchor.isShowing()) {
            open = new ExecPicker(anchor, v -> yes.run(), hoverEnabled);
            open.show(open.ask(text, yesLabel, null));
        }
    }

    /** Shows what {@code choices} says now in the list under {@code anchor}, if that is open. */
    static void update(JButton anchor, Supplier<Choices> choices) {
        ExecPicker it = open;
        if (it != null && it.anchor == anchor && anchor.isShowing() && it.answers.isEmpty()) {
            it.refill(choices.get());
        }
    }

    private void refill(Choices choices) {
        PickItem was = opened;
        rows.forEach(HoverClickPoller::unregister);
        rows.clear();
        innerSide.removeAll();
        opened = null;
        window.setContentPane(content(choices));
        PickItem again = was == null ? null : PickItem.find(shown, was.value());
        if (again != null && !again.more().isEmpty()) {
            showMore(again);
        }
        window.pack();
        locate();
        window.repaint();
    }

    private void locate() {
        // A list that opens another beside it starts at the button, so that the first one never moves.
        boolean centred = shown.stream().allMatch(i -> i.more().isEmpty());
        window.setLocation(place(new Rectangle(anchor.getLocationOnScreen(), anchor.getSize()), largest(),
                anchor.getGraphicsConfiguration().getBounds(), centred));
    }

    private void show(JPanel content) {
        window = new JWindow(SwingUtilities.getWindowAncestor(anchor));
        window.setFocusableWindowState(false);
        window.setAlwaysOnTop(true);
        window.setContentPane(content);
        window.pack();
        locate();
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
        for (JButton b : answers) {
            if (p != null && !ExecOverlayButtonSupport.containsScreenPoint(b, p)) {
                b.putClientProperty(ARMED, Boolean.TRUE);
            }
        }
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
        int below = foot == null ? 0 : foot.getPreferredSize().height;
        for (PickItem item : shown) {
            if (!item.more().isEmpty()) {
                Dimension d = columns(innerRows(item), false).getPreferredSize();
                width = Math.max(width, outer.getPreferredSize().width + d.width + 3);
                height = Math.max(height, d.height + below + 2);
            }
        }
        return new Dimension(width, height);
    }

    /** In place of the rows: {@code text}, and the buttons {@code yesLabel} and Back. */
    JPanel ask(String text, String yesLabel, String value) {
        rows.forEach(HoverClickPoller::unregister);
        rows.clear();
        innerSide.removeAll();
        opened = null;
        shown = List.of();
        JPanel all = new JPanel(new BorderLayout());
        all.setBackground(EdoUi.Internal.HIT_PLATE_BG);
        all.setBorder(BorderFactory.createLineBorder(EdoUi.User.MAIN_TEXT));
        JLabel q = note(text);
        q.setForeground(EdoUi.User.MAIN_TEXT);
        q.setBorder(BorderFactory.createEmptyBorder(6, 10, 6, 10));
        all.add(q, BorderLayout.NORTH);
        JPanel buttons = new JPanel(new GridLayout(1, 2));
        buttons.setBackground(EdoUi.Internal.HIT_PLATE_BG);
        buttons.setBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, EdoUi.User.MAIN_TEXT));
        buttons.add(answer(yesLabel, () -> {
            close();
            onPick.accept(value);
        }));
        buttons.add(answer("Back", this::close));
        all.add(buttons, BorderLayout.CENTER);
        holder.removeAll();
        holder.add(all, BorderLayout.NORTH);
        if (window != null) {
            // Where the list was, and as large: the pointer is on the row picked, and leaving the window closes it.
            Rectangle was = window.getBounds();
            holder.revalidate();
            window.setBounds(keep(was, holder.getPreferredSize()));
            window.validate();
            window.repaint();
        }
        return holder;
    }

    /** The list's place and size, larger where the question needs more. */
    static Rectangle keep(Rectangle was, Dimension needs) {
        return new Rectangle(was.x, was.y, Math.max(was.width, needs.width), Math.max(was.height, needs.height));
    }

    private JButton answer(String label, Runnable action) {
        JButton b = new JButton(label);
        b.setFont(OverlayPreferences.getUiFont());
        b.setForeground(EdoUi.User.MAIN_TEXT);
        b.setBackground(EdoUi.Internal.HIT_PLATE_BG);
        b.setFocusable(false);
        b.setBorder(BorderFactory.createEmptyBorder(6, 14, 6, 14));
        b.setContentAreaFilled(false);
        b.setOpaque(true);
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        b.getModel().addChangeListener(e -> b.setBackground(
                b.getModel().isRollover() ? highlight() : EdoUi.Internal.HIT_PLATE_BG));
        b.addActionListener(e -> action.run());
        answers.add(b);
        rows.add(b);
        // A click always counts; resting only on a button the pointer has come onto since it was shown.
        HoverClickPoller.register(b, PICK_HOVER_MS, () -> {
            if (b.getClientProperty(ARMED) != null) {
                b.doClick();
            }
        }, hoverEnabled);
        return b;
    }

    JPanel content(Choices c) {
        answers.clear();
        shown = c.items();
        JPanel all = new JPanel(new BorderLayout());
        all.setBackground(EdoUi.Internal.HIT_PLATE_BG);
        all.setBorder(BorderFactory.createLineBorder(EdoUi.User.MAIN_TEXT));
        innerSide.setBackground(EdoUi.Internal.HIT_PLATE_BG);
        List<Row> list = new ArrayList<>();
        for (PickItem i : c.first()) {
            list.add(new Row(i, false));
        }
        for (PickItem i : shown) {
            list.add(new Row(i, !i.more().isEmpty()));
        }
        if (shown.isEmpty()) {
            list.add(new Row(new PickItem(c.empty(), null, List.of()), false));
        }
        outer = columns(list, true);
        all.add(outer, BorderLayout.WEST);
        all.add(innerSide, BorderLayout.CENTER);
        foot = foot(c);
        if (foot != null) {
            all.add(foot, BorderLayout.SOUTH);
        }
        holder.removeAll();
        holder.add(all, BorderLayout.CENTER);
        return holder;
    }

    /** Below the rows: stations that cannot be shown at their body, and what the signs mean; null without any. */
    private static JPanel foot(Choices c) {
        Font font = OverlayPreferences.getUiFont();
        List<JLabel> lines = new ArrayList<>();
        if (c.stationsFailed()) {
            lines.add(note("Stations unknown: no answer from EDSM"));
        }
        if (!c.unplaced().isEmpty()) {
            lines.add(note("Planet not known:"));
            for (Station s : c.unplaced().subList(0, Math.min(MAX_UNPLACED, c.unplaced().size()))) {
                lines.add(note(StationMarks.named(List.of(s), font)));
            }
            if (c.unplaced().size() > MAX_UNPLACED) {
                lines.add(note("+" + (c.unplaced().size() - MAX_UNPLACED)));
            }
        }
        if (!c.unplaced().isEmpty() || c.items().stream().anyMatch(i -> !i.allStations().isEmpty())) {
            lines.add(note(StationMarks.legend(font)));
        }
        if (lines.isEmpty()) {
            return null;
        }
        JPanel p = new JPanel(new GridLayout(0, 1));
        p.setBackground(EdoUi.Internal.HIT_PLATE_BG);
        p.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, EdoUi.User.MAIN_TEXT),
                BorderFactory.createEmptyBorder(4, 0, 0, 0)));
        lines.forEach(p::add);
        return p;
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
            alignStations(buttonsIn(column));
            all.add(column);
        }
        return all;
    }

    /** Starts the stations of a column at one place, after the longest label that has any. */
    private static void alignStations(List<JButton> column) {
        List<JButton> with = column.stream().filter(b -> b.getIcon() instanceof StationMarks).toList();
        int widest = with.stream().mapToInt(ExecPicker::labelWidth).max().orElse(0);
        with.forEach(b -> b.setIconTextGap(widest - labelWidth(b) + 12));
    }

    private static int labelWidth(JButton b) {
        return b.getFontMetrics(b.getFont()).stringWidth(b.getText());
    }

    private static JLabel note(Icon marks) {
        JLabel l = note("");
        l.setIcon(marks);
        return l;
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
        Arrow arrow = row.opensMore() ? new Arrow(false, font) : null;
        // A planet's row stands for its moons as well; opening it names the stations of each.
        List<Station> stations = row.opensMore() ? row.item().allStations() : row.item().stations();
        b.setIcon(stations.isEmpty() ? arrow : row.opensMore() ? StationMarks.counted(stations, font, arrow)
                : StationMarks.named(stations, font));
        if (!live) {
            return b;
        }
        b.getModel().addChangeListener(e -> b.setBackground(
                b.getModel().isRollover() ? highlight() : EdoUi.Internal.HIT_PLATE_BG));
        b.addActionListener(e -> {
            if (row.opensMore()) {
                showMore(row.item());
            } else {
                String asked = question == null ? null : question.apply(row.item());
                if (asked == null) {
                    close();
                    onPick.accept(row.item().value());
                } else {
                    ask(asked, "Jump", row.item().value());
                }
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
        opened = item;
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
    /** @param color null for the usual colours */
    record Arrow(boolean down, Font font, Color color) implements Icon {

        Arrow(boolean down, Font font) {
            this(down, font, null);
        }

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
            g2.setColor(color != null ? color : c.isEnabled() ? EdoUi.User.MAIN_TEXT : EdoUi.Internal.OUTLINE_IDLE);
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
