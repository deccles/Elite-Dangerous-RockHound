package org.dce.ed;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dialog;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Rectangle;
import java.awt.Window;
import java.awt.event.KeyEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.KeyStroke;
import javax.swing.ScrollPaneConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;

import org.dce.ed.SetupGuideChecks.Item;
import org.dce.ed.SetupGuideChecks.State;
import org.dce.ed.ui.EdoDialogTitleBar;
import org.dce.ed.ui.EdoUi;
import org.dce.ed.ui.OverlayCheckBoxStyle;
import org.dce.ed.ui.OverlayOutlineButtonStyle;
import org.dce.ed.ui.tour.RockHoundTour;
import org.dce.ed.util.AppIconUtil;

/**
 * Tells a commander what in their own setup would stop RockHound's features from working, and how to put it right. It
 * stays on top of the game, so that the steps can be followed in Elite's menus, and ticks things off as they are done.
 */
public final class SetupGuide {

    private static final int STARTUP_DELAY_MS = 3_000;
    private static final int RECHECK_MS = 3_000;
    private static final int TEXT_WIDTH = 460;

    private static SetupGuide open;

    private final JDialog dialog = new JDialog((Window) null, "RockHound setup", Dialog.ModalityType.MODELESS);
    private final JPanel list = new JPanel();
    private final JScrollPane scroll = new JScrollPane(list, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
            ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
    private final AtomicBoolean checking = new AtomicBoolean();
    private List<Item> shown;

    private SetupGuide(List<Item> items) {
        dialog.setUndecorated(true);
        dialog.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
        dialog.setAlwaysOnTop(true);
        dialog.setModalExclusionType(Dialog.ModalExclusionType.APPLICATION_EXCLUDE); // the preferences may be open
        AppIconUtil.applyAppIcon(dialog, AppIconUtil.APP_ICON_RESOURCE);
        dialog.getRootPane().setBorder(BorderFactory.createLineBorder(EdoUi.Internal.TITLEBAR_BG_HOVER, 1));
        dialog.getRootPane().registerKeyboardAction(e -> dialog.dispose(),
                KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), JComponent.WHEN_IN_FOCUSED_WINDOW);
        dialog.setContentPane(content());
        show(items);

        Timer recheck = new Timer(RECHECK_MS, e -> recheck());
        dialog.addWindowListener(new WindowAdapter() {
            @Override
            public void windowOpened(WindowEvent e) {
                recheck.start();
            }

            @Override
            public void windowClosed(WindowEvent e) {
                recheck.stop();
                open = null;
            }
        });
    }

    /** Opens the guide on the first run, and later only when something needs fixing, unless it was turned off. */
    static void showAtStartup(Window near) {
        if (!OverlayPreferences.isSetupGuideAtStartup()) {
            return;
        }
        inBackground(() -> {
            Thread.sleep(STARTUP_DELAY_MS);
            List<Item> items = SetupGuideChecks.check(SetupGuideChecks.look());
            if (wantedAtStartup(OverlayPreferences.isSetupGuideSeen(), items)) {
                SwingUtilities.invokeLater(() -> open(near, items, false));
            }
        });
    }

    static boolean wantedAtStartup(boolean seen, List<Item> items) {
        return !seen || items.stream().anyMatch(i -> i.state() == State.FIX);
    }

    /** Opens the guide because the commander asked for it. */
    public static void open(Window near) {
        inBackground(() -> {
            List<Item> items = SetupGuideChecks.check(SetupGuideChecks.look());
            SwingUtilities.invokeLater(() -> open(near, items, true));
        });
    }

    private static void open(Window near, List<Item> items, boolean takeFocus) {
        if (open != null) {
            open.show(items);
            open.dialog.toFront();
            return;
        }
        open = new SetupGuide(items);
        JDialog d = open.dialog;
        d.setAutoRequestFocus(takeFocus); // at startup the commander may already be flying
        d.setLocationRelativeTo(near != null && near.isShowing() ? near : null);
        Rectangle screen = d.getGraphicsConfiguration().getBounds();
        d.setLocation(Math.max(screen.x, Math.min(d.getX(), screen.x + screen.width - d.getWidth())),
                Math.max(screen.y, Math.min(d.getY(), screen.y + screen.height - d.getHeight())));
        d.setVisible(true);
        OverlayPreferences.setSetupGuideSeen();
    }

    private interface Job {
        void run() throws InterruptedException;
    }

    private static void inBackground(Job job) {
        Thread.ofPlatform().daemon().name("setup-guide").start(() -> {
            try {
                job.run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private void recheck() {
        if (!checking.compareAndSet(false, true)) {
            return;
        }
        inBackground(() -> {
            try {
                List<Item> items = SetupGuideChecks.check(SetupGuideChecks.look());
                SwingUtilities.invokeLater(() -> show(items));
            } finally {
                checking.set(false);
            }
        });
    }

    private JPanel content() {
        JPanel root = new JPanel(new BorderLayout());
        root.setBackground(EdoUi.User.BACKGROUND);
        root.add(new EdoDialogTitleBar(dialog, "RockHound setup"), BorderLayout.NORTH);

        list.setLayout(new BoxLayout(list, BoxLayout.Y_AXIS));
        list.setOpaque(true);
        list.setBackground(EdoUi.User.BACKGROUND);
        list.setBorder(new EmptyBorder(12, 16, 8, 16));
        scroll.setBorder(null);
        scroll.getViewport().setBackground(EdoUi.User.BACKGROUND);
        scroll.getVerticalScrollBar().setUnitIncrement(16);
        root.add(scroll, BorderLayout.CENTER);

        JCheckBox hide = new JCheckBox("Don't show this at startup", !OverlayPreferences.isSetupGuideAtStartup());
        OverlayCheckBoxStyle.apply(hide);
        hide.setFont(font(Font.PLAIN, -2));
        hide.setForeground(EdoUi.Internal.MENU_FG_LIGHT);
        hide.setToolTipText("You can open it again from Preferences > Overlay.");
        hide.addActionListener(e -> OverlayPreferences.setSetupGuideAtStartup(!hide.isSelected()));
        JButton close = new JButton("Close");
        OverlayOutlineButtonStyle.applyPrimaryHitSafe(close, OverlayPreferences.getUiFont());
        close.addActionListener(e -> dialog.dispose());
        JPanel footer = new JPanel(new BorderLayout());
        footer.setOpaque(false);
        footer.setBorder(new EmptyBorder(8, 16, 14, 16));
        footer.add(hide, BorderLayout.WEST);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        buttons.setOpaque(false);
        buttons.add(tourButton(dialog::dispose, RockHoundTour::open));
        buttons.add(close);
        footer.add(buttons, BorderLayout.EAST);
        root.add(footer, BorderLayout.SOUTH);
        return root;
    }

    /** The guide stays on top of everything, so it makes way for the tour. */
    static JButton tourButton(Runnable closeGuide, Runnable openTour) {
        JButton tour = new JButton("Take the tour");
        OverlayOutlineButtonStyle.applyPrimaryHitSafe(tour, OverlayPreferences.getUiFont());
        tour.setToolTipText("Closes this guide. You can open it again from Preferences > Overlay.");
        tour.addActionListener(e -> {
            closeGuide.run();
            openTour.run();
        });
        return tour;
    }

    private void show(List<Item> items) {
        if (items.equals(shown)) {
            return;
        }
        shown = items;
        fill(list, items);
        list.revalidate();
        list.repaint();
        scroll.setPreferredSize(null);
        Dimension want = list.getPreferredSize();
        int most = java.awt.GraphicsEnvironment.isHeadless() ? 800
                : dialog.getGraphicsConfiguration().getBounds().height * 3 / 4;
        scroll.setPreferredSize(new Dimension(want.width + scroll.getVerticalScrollBar().getPreferredSize().width,
                Math.min(want.height, most)));
        dialog.pack();
    }

    static void fill(JPanel list, List<Item> items) {
        list.removeAll();
        long fixes = items.stream().filter(i -> i.state() == State.FIX).count();
        add(list, text(headline(fixes), font(Font.BOLD, 2), EdoUi.User.MAIN_TEXT), 4);
        if (items.stream().anyMatch(i -> i.state() != State.OK)) {
            add(list, text("Follow the steps in Elite while this stays open. It ticks things off by itself. Your "
                    + "controller buttons can stay: every control in Elite has two slots.", font(Font.PLAIN, -2),
                    EdoUi.Internal.MENU_FG_LIGHT), 12);
        }
        for (Item item : items) {
            if (item.state() == State.OK) {
                add(list, text("\u2713  " + item.title(), font(Font.PLAIN, -1), EdoUi.User.PRIMARY_HIGHLIGHT), 4);
                continue;
            }
            boolean fix = item.state() == State.FIX;
            add(list, text((fix ? "Fix: " : "Optional: ") + item.title(), font(Font.BOLD, 0),
                    fix ? EdoUi.User.WARNING : EdoUi.User.MAIN_TEXT), 2);
            add(list, text(item.text(), font(Font.PLAIN, -1), EdoUi.Internal.MENU_FG_LIGHT), 2);
            for (int i = 0; i < item.steps().size(); i++) {
                String number = item.steps().size() == 1 ? "\u2022  " : (i + 1) + ".  ";
                add(list, text(number + item.steps().get(i), font(Font.PLAIN, -1), Color.WHITE), 2);
            }
            add(list, null, 10);
        }
    }

    static String headline(long fixes) {
        return fixes == 0 ? "You're ready to fly, commander"
                : fixes == 1 ? "One thing to fix before you fly" : fixes + " things to fix before you fly";
    }

    private static void add(JPanel list, JLabel label, int gap) {
        if (label != null) {
            label.setAlignmentX(Component.LEFT_ALIGNMENT);
            list.add(label);
        }
        list.add(Box.createVerticalStrut(gap));
    }

    private static JLabel text(String s, Font font, Color color) {
        String html = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        JLabel label = new JLabel("<html><body style='width:" + TEXT_WIDTH + "px'>" + html + "</body></html>");
        label.setFont(font);
        label.setForeground(color);
        return label;
    }

    private static Font font(int style, int larger) {
        Font f = OverlayPreferences.getUiFont();
        return f.deriveFont(style, Math.max(12f, f.getSize2D() + larger));
    }
}
