package org.dce.ed.ui.tour;

import java.awt.Component;
import java.awt.Container;
import java.awt.Frame;
import java.awt.KeyEventPostProcessor;
import java.awt.KeyboardFocusManager;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.KeyEvent;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JViewport;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

import org.dce.ed.EliteOverlayTabbedPane;
import org.dce.ed.MouseInteractionMode;
import org.dce.ed.OverlayContentPanel;
import org.dce.ed.OverlayFrame;
import org.dce.ed.OverlayPreferences;
import org.dce.ed.TitleBarPanel;
import org.dce.ed.exec.ExecShortcutKeys;
import org.dce.ed.ui.ScrollableTabBar;
import org.dce.ed.ui.tabdock.OverlayTabId;

/**
 * Short tour of the RockHound window: how to move tabs, and what the main tabs are for.
 * <p>
 * {@link #open()} is the only way in. The tour works in the ordinary window and in the overlay, and carries on when
 * the user switches between them. It only points at things: it opens no tab, moves none and writes no preference.
 */
public final class RockHoundTour {

    private static final int FOLLOW_MS = 200;

    private static RockHoundTour current;
    /** Screen area the card must stay on. Tests replace it to keep their windows off the real screen. */
    static Function<Window, Rectangle> screens = RockHoundTour::usableScreen;

    private final OverlayContentPanel content;
    private final Timer follow = new Timer(FOLLOW_MS, e -> refresh());
    private final KeyEventPostProcessor escape = this::onKey;
    private final List<TourHighlight> highlights = new ArrayList<>();
    /** Tab strips the tour scrolled, and where they were. */
    private final Map<JViewport, Point> scrolled = new IdentityHashMap<>();

    private List<TourStep> steps = List.of();
    private String stepId;
    private int index;
    private TourCard card;
    private boolean closed;

    private RockHoundTour(OverlayContentPanel content) {
        this.content = content;
    }

    /** Starts the tour at its first step. Does nothing when there is no RockHound window. Any thread. */
    public static void open() {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(RockHoundTour::open);
            return;
        }
        OverlayContentPanel content = findContent();
        if (content != null) {
            openOn(content);
        }
    }

    /** Ends the tour if it is open. Any thread. */
    public static void close() {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(RockHoundTour::close);
            return;
        }
        if (current != null) {
            current.end();
        }
    }

    /** On the EDT. */
    static RockHoundTour openOn(OverlayContentPanel content) {
        close();
        RockHoundTour tour = new RockHoundTour(content);
        current = tour;
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventPostProcessor(tour.escape);
        tour.refresh();
        tour.follow.start();
        return tour;
    }

    static RockHoundTour current() {
        return current;
    }

    private static OverlayContentPanel findContent() {
        OverlayContentPanel hidden = null;
        for (Window w : Window.getWindows()) {
            OverlayContentPanel found = w.isDisplayable() ? find(w, OverlayContentPanel.class) : null;
            if (found != null && found.isShowing()) {
                return found;
            }
            hidden = found != null ? found : hidden;
        }
        return hidden;
    }

    void next() {
        if (index >= steps.size() - 1) {
            end();
        } else {
            go(index + 1);
        }
    }

    void back() {
        go(Math.max(0, index - 1));
    }

    private void go(int to) {
        index = to;
        stepId = steps.get(to).id();
        render();
        scrollToTarget();
        point();
    }

    private void end() {
        if (closed) {
            return;
        }
        closed = true;
        follow.stop();
        KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventPostProcessor(escape);
        highlights.forEach(TourHighlight::remove);
        highlights.clear();
        scrolled.forEach((viewport, position) -> {
            viewport.setViewPosition(position);
            refreshChevrons(viewport);
        });
        scrolled.clear();
        disposeCard();
        if (current == this) {
            current = null;
        }
    }

    /** Catches up with the window: moved, switched between window and overlay, tabs moved, hidden or rebuilt. */
    void refresh() {
        if (closed) {
            return;
        }
        Window host = SwingUtilities.getWindowAncestor(content);
        if (host == null || !host.isShowing()) {
            // Between the two windows, or minimized to nothing: the card returns with the window.
            highlights.forEach(TourHighlight::remove);
            if (card != null) {
                card.setVisible(false);
            }
            return;
        }
        boolean newCard = card == null || card.getOwner() != host;
        if (newCard) {
            disposeCard();
            card = new TourCard(host, this::end, this::back, this::next);
        }
        List<TourStep> now = TourScript.steps(facts(host));
        if (newCard || !now.equals(steps)) {
            boolean first = stepId == null;
            int previous = index;
            steps = now;
            index = Math.min(previous, steps.size() - 1);
            for (int i = 0; i < steps.size(); i++) {
                if (steps.get(i).id().equals(stepId)) {
                    index = i;
                }
            }
            stepId = steps.get(index).id();
            render();
            if (first) {
                scrollToTarget();
            }
        }
        point();
        if (!card.isVisible()) {
            card.setVisible(true);
        }
    }

    private void render() {
        card.showStep(steps, index);
    }

    /** Puts the frames and the card where they belong for this step. */
    private void point() {
        List<TourHighlight.Place> places = TourHighlight.merge(targets(steps.get(index)).stream()
                .map(TourHighlight::placeFor).filter(Objects::nonNull).toList());
        while (highlights.size() < places.size()) {
            highlights.add(new TourHighlight());
        }
        List<Rectangle> clear = new ArrayList<>();
        for (int i = 0; i < highlights.size(); i++) {
            TourHighlight h = highlights.get(i);
            if (i < places.size()) {
                h.show(places.get(i));
                clear.add(new Rectangle(h.getLocationOnScreen(), h.getSize()));
            } else {
                h.remove();
            }
        }
        if (!card.isMovedByUser()) {
            Window host = card.getOwner();
            Point at = TourPlacement.place(host.getBounds(), screens.apply(host), card.getSize(), clear);
            if (!at.equals(card.getLocation())) {
                card.setLocation(at);
            }
        }
    }

    private static Rectangle usableScreen(Window host) {
        var gc = host.getGraphicsConfiguration();
        Rectangle screen = gc.getBounds();
        var insets = Toolkit.getDefaultToolkit().getScreenInsets(gc);
        return new Rectangle(screen.x + insets.left, screen.y + insets.top,
                screen.width - insets.left - insets.right, screen.height - insets.top - insets.bottom);
    }

    private List<JComponent> targets(TourStep step) {
        EliteOverlayTabbedPane tabs = content.getTabbedPane();
        Window host = card.getOwner();
        List<JComponent> found = new ArrayList<>();
        for (TourStep.Target t : step.targets()) {
            JComponent c = switch (t.part()) {
                case TAB -> tabs.getTabButton(t.card());
                case TAB_STRIP -> (JComponent) SwingUtilities.getAncestorOfClass(
                        ScrollableTabBar.class, tabs.getTabStrip());
                case MOUSE_BUTTON -> find(host, TitleBarPanel.PassThroughToggleButton.class);
                case SETTINGS_BUTTON -> find(host, TitleBarPanel.SettingsButton.class);
            };
            if (c != null && !isMinimized(SwingUtilities.getWindowAncestor(c))) {
                found.add(c);
            }
        }
        return found;
    }

    private static boolean isMinimized(Window w) {
        return w instanceof Frame f && (f.getExtendedState() & Frame.ICONIFIED) != 0;
    }

    /** A narrow window shows only some of its tabs. */
    private void scrollToTarget() {
        for (JComponent c : targets(steps.get(index))) {
            if (c instanceof JButton && SwingUtilities.getAncestorOfClass(JViewport.class, c) instanceof JViewport v) {
                Point before = v.getViewPosition();
                c.scrollRectToVisible(new Rectangle(0, 0, c.getWidth(), c.getHeight()));
                if (!before.equals(v.getViewPosition())) {
                    scrolled.putIfAbsent(v, before);
                    refreshChevrons(v);
                }
                return;
            }
        }
    }

    private static void refreshChevrons(JViewport v) {
        if (SwingUtilities.getAncestorOfClass(ScrollableTabBar.class, v) instanceof ScrollableTabBar bar) {
            bar.refreshLayout();
        }
    }

    private TourScript.Facts facts(Window host) {
        EliteOverlayTabbedPane tabs = content.getTabbedPane();
        List<OverlayTabId> main = new ArrayList<>();
        for (Component c : tabs.getTabStrip().getComponents()) {
            if (c instanceof JButton b && b.isVisible()) {
                OverlayTabId.fromCardName(tabs.cardNameForTabButton(b)).ifPresent(main::add);
            }
        }
        List<OverlayTabId> floating = new ArrayList<>();
        for (OverlayTabId id : OverlayTabId.values()) {
            JButton b = tabs.getTabButton(id.cardName());
            if (b != null && b.isVisible() && b.getParent() != null && b.getParent() != tabs.getTabStrip()) {
                floating.add(id);
            }
        }
        return new TourScript.Facts(main, floating, modeOf(host),
                keyName(OverlayPreferences.getPassThroughToggleKeyCode()),
                keyName(OverlayPreferences.getNextShownTabKeyCode()), OverlayPreferences.isSystemPlanMapEnabled());
    }

    private static TourScript.WindowMode modeOf(Window host) {
        if (!(host instanceof OverlayFrame overlay)) {
            return TourScript.WindowMode.WINDOW;
        }
        return overlay.getMouseInteractionMode() == MouseInteractionMode.FULL_PASS_THROUGH
                ? TourScript.WindowMode.OVERLAY_FULL_PASS_THROUGH : TourScript.WindowMode.OVERLAY;
    }

    private static String keyName(int keyCode) {
        return keyCode > 0 ? ExecShortcutKeys.toDisplayString(keyCode) : null;
    }

    private boolean onKey(KeyEvent e) {
        Window host = card != null ? card.getOwner() : null;
        if (e.getID() == KeyEvent.KEY_PRESSED && e.getKeyCode() == KeyEvent.VK_ESCAPE && !e.isConsumed()
                && host != null && Objects.equals(host,
                        KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusedWindow())) {
            end();
        }
        return false;
    }

    private void disposeCard() {
        if (card != null) {
            card.dispose();
            card = null;
        }
    }

    private static <T extends Component> T find(Component root, Class<T> type) {
        if (type.isInstance(root)) {
            return type.cast(root);
        }
        if (root instanceof Container c) {
            for (Component child : c.getComponents()) {
                T found = find(child, type);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    TourCard card() {
        return card;
    }

    List<TourStep> steps() {
        return steps;
    }

    int index() {
        return index;
    }

    List<TourHighlight> shownHighlights() {
        return highlights.stream().filter(h -> h.getParent() != null).toList();
    }
}
