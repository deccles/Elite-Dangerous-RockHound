package org.dce.ed.exec;

import java.awt.BasicStroke;
import java.awt.Component;
import java.awt.Container;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridLayout;
import java.awt.LayoutManager;
import java.awt.MouseInfo;
import java.awt.Point;
import java.awt.PointerInfo;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.util.List;
import java.util.function.BooleanSupplier;

import javax.swing.AbstractButton;
import javax.swing.BorderFactory;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JPanel;
import javax.swing.JToggleButton;
import javax.swing.JWindow;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

import org.dce.ed.OverlayPreferences;
import org.dce.ed.ui.EdoUi;
import org.dce.ed.ui.HoverClickPoller;

/**
 * The V at the right end of a script's button: it opens the script's options, to be ticked, while the rest of the button
 * still starts the script. The list is a window of its own that never takes the focus, and stays until the pointer leaves.
 */
final class ScriptOptionsMenu {

    private static final String MENU_KEY = "edo.execOptions";
    private static final int WIDTH = 34;
    private static final int LEAVE_MS = 700;

    private static JWindow open;
    private static JButton openFor;
    private static Timer leaveTimer;
    private static long leftAt;

    private ScriptOptionsMenu() {
    }

    /** Adds the V when the script has options. */
    static void addTo(JButton button, ExecBinding binding, ExecTriggerService service, BooleanSupplier hoverEnabled) {
        if (ScriptOption.of(binding).isEmpty()) {
            return;
        }
        JButton v = new JButton(new ExecPicker.Arrow(true, OverlayPreferences.getUiFont()));
        v.setFocusable(false);
        v.setOpaque(false);
        v.setContentAreaFilled(false);
        v.setBorder(BorderFactory.createMatteBorder(0, 1, 0, 0, EdoUi.User.MAIN_TEXT));
        v.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        v.setToolTipText("Options for this script");
        v.addActionListener(e -> toggle(button, binding, service, hoverEnabled));
        HoverClickPoller.register(v, ExecOverlayButtonSupport.BUTTON_HOVER_DELAY_MS, v::doClick, hoverEnabled);
        button.putClientProperty(MENU_KEY, v);
        button.setLayout(new AtRightEnd());
        button.add(v);
        ExecOverlayButtonSupport.fit(button);
    }

    /** Room for the V in {@code button}, and as much on the left to keep the name in the middle; 0 without one. */
    static int width(JButton button) {
        return button.getClientProperty(MENU_KEY) == null ? 0 : 2 * WIDTH;
    }

    /** Whether the pointer rests on the V: that is no hover on the button itself. */
    static boolean pointedAt(JButton button) {
        PointerInfo pointer = java.awt.GraphicsEnvironment.isHeadless() ? null : MouseInfo.getPointerInfo();
        return button.getClientProperty(MENU_KEY) instanceof JButton v && pointer != null
                && ExecOverlayButtonSupport.containsScreenPoint(v, pointer.getLocation());
    }

    private static void toggle(JButton button, ExecBinding binding, ExecTriggerService service,
            BooleanSupplier hoverEnabled) {
        boolean wasHere = openFor == button;
        close();
        if (wasHere || !button.isShowing()) {
            return;
        }
        JWindow w = new JWindow(SwingUtilities.getWindowAncestor(button));
        w.setFocusableWindowState(false);
        w.setAlwaysOnTop(true);
        w.setContentPane(content(binding, ScriptOption.of(binding), service, hoverEnabled));
        w.pack();
        Rectangle at = new Rectangle(button.getLocationOnScreen(), button.getSize());
        at.setBounds(at.x + at.width - Math.min(at.width, w.getWidth()), at.y, Math.min(at.width, w.getWidth()),
                at.height);
        w.setLocation(ExecPicker.place(at, w.getSize(), button.getGraphicsConfiguration().getBounds(), true));
        w.setVisible(true);
        open = w;
        openFor = button;
        leftAt = -1;
        leaveTimer = new Timer(100, e -> closeWhenLeft());
        leaveTimer.start();
    }

    static JPanel content(ExecBinding binding, List<ScriptOption> options, ExecTriggerService service,
            BooleanSupplier hoverEnabled) {
        JPanel all = new JPanel(new GridLayout(0, 1));
        all.setBackground(EdoUi.Internal.HIT_PLATE_BG);
        all.setBorder(BorderFactory.createLineBorder(EdoUi.User.MAIN_TEXT));
        String id = binding.getId();
        for (ScriptOption option : options) {
            JToggleButton b = new JToggleButton(option.label(), new Tick(), binding.isScriptOptionOn(option));
            b.setFont(OverlayPreferences.getUiFont());
            b.setForeground(EdoUi.User.MAIN_TEXT);
            b.setBackground(EdoUi.Internal.HIT_PLATE_BG);
            b.setHorizontalAlignment(SwingConstants.LEFT);
            b.setIconTextGap(8);
            b.setFocusable(false);
            b.setContentAreaFilled(false);
            b.setOpaque(true);
            b.setBorder(BorderFactory.createEmptyBorder(6, 10, 6, 14));
            b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            b.addActionListener(e -> {
                binding.setScriptOption(option.symbol(), b.isSelected());
                service.setScriptOption(id, option.symbol(), b.isSelected());
            });
            HoverClickPoller.register(b, ExecPicker.PICK_HOVER_MS, b::doClick, hoverEnabled);
            all.add(b);
        }
        return all;
    }

    private static void closeWhenLeft() {
        PointerInfo pointer = MouseInfo.getPointerInfo();
        Point p = pointer == null ? null : pointer.getLocation();
        long now = System.currentTimeMillis();
        if (!openFor.isShowing()) {
            close();
        } else if (p != null && (open.getBounds().contains(p)
                || ExecOverlayButtonSupport.containsScreenPoint(openFor, p))) {
            leftAt = -1;
        } else if (leftAt < 0) {
            leftAt = now;
        } else if (now - leftAt >= LEAVE_MS) {
            close();
        }
    }

    private static void close() {
        if (open != null) {
            leaveTimer.stop();
            for (Component c : open.getContentPane().getComponents()) {
                HoverClickPoller.unregister((AbstractButton) c);
            }
            open.dispose();
        }
        open = null;
        openFor = null;
    }

    /** Lays the V over the right end of the button, inside its border line. */
    private static final class AtRightEnd implements LayoutManager {
        @Override
        public void layoutContainer(Container button) {
            for (Component c : button.getComponents()) {
                c.setBounds(button.getWidth() - WIDTH - 2, 5, WIDTH, button.getHeight() - 10);
            }
        }

        @Override
        public Dimension preferredLayoutSize(Container button) {
            // A button with something in it no longer measures its own text.
            AbstractButton b = (AbstractButton) button;
            java.awt.FontMetrics letters = b.getFontMetrics(b.getFont());
            java.awt.Insets around = b.getInsets();
            return new Dimension(letters.stringWidth(b.getText()) + around.left + around.right,
                    letters.getHeight() + around.top + around.bottom);
        }

        @Override
        public Dimension minimumLayoutSize(Container button) {
            return preferredLayoutSize(button);
        }

        @Override
        public void addLayoutComponent(String name, Component c) {
        }

        @Override
        public void removeLayoutComponent(Component c) {
        }
    }

    /** A box, with a tick in it when the button is selected. */
    private static final class Tick implements Icon {
        private final int size = Math.max(12, OverlayPreferences.getUiFont().getSize());

        @Override
        public int getIconWidth() {
            return size;
        }

        @Override
        public int getIconHeight() {
            return size;
        }

        @Override
        public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(EdoUi.User.MAIN_TEXT);
            g2.drawRect(x, y, size - 1, size - 1);
            if (((AbstractButton) c).isSelected()) {
                g2.setStroke(new BasicStroke(2f));
                g2.drawPolyline(new int[] { x + size / 5, x + size * 2 / 5, x + size * 4 / 5 },
                        new int[] { y + size / 2, y + size * 3 / 4, y + size / 4 }, 3);
            }
            g2.dispose();
        }
    }
}
