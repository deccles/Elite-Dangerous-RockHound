package org.dce.ed.ui.tour;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.awt.Window;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import javax.swing.JButton;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;

import org.dce.ed.DecoratedOverlayDialog;
import org.dce.ed.EliteOverlayTabbedPane;
import org.dce.ed.MouseInteractionMode;
import org.dce.ed.OverlayContentPanel;
import org.dce.ed.OverlayFrame;
import org.dce.ed.OverlayPreferences;
import org.dce.ed.TestEnvironment;
import org.dce.ed.ui.tabdock.FloatingTabFrame;
import org.dce.ed.util.WindowsNativeMousePassThrough;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.sun.jna.Native;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef.HWND;
import com.sun.jna.platform.win32.WinUser;

/**
 * The tour on the real RockHound windows. They stay far off the screen and never take the focus. Laying the window out
 * writes preferences, so this runs only when the JVM's preferences could be put in memory (run the class by itself).
 */
class RockHoundTourTest {

    private static final Rectangle SCREEN = new Rectangle(-20_000, 0, 1500, 1000);

    static {
        TestEnvironment.ensureTestIsolation();
    }

    private static OverlayContentPanel content;
    private static OverlayFrame overlay;
    private static DecoratedOverlayDialog window;

    @BeforeAll
    static void buildWindows() throws Exception {
        assumeTrue(WindowsNativeMousePassThrough.isWindows(), "The windows are laid out for Windows");
        assumeFalse(GraphicsEnvironment.isHeadless(), "Requires a display");
        assumeTrue(MemoryPreferencesFactory.install(), "Preferences are already the user's own in this JVM");
        RockHoundTour.screens = w -> new Rectangle(SCREEN);
        edt(() -> {
            OverlayPreferences.applyThemeToEdoUi();
            content = new OverlayContentPanel(OverlayPreferences::isOverlayFullMousePassThrough);
            overlay = new OverlayFrame(content);
            window = new DecoratedOverlayDialog(overlay, content, "EDO");
            window.setOnRequestSwitchToPassThrough(() -> { });
            window.setFocusableWindowState(false);
            window.setBounds(-19_600, 60, 620, 600);
            overlay.setBounds(-19_600, 60, 620, 600);
        });
    }

    @AfterEach
    void closeTour() throws Exception {
        edt(RockHoundTour::close);
    }

    @AfterAll
    static void disposeWindows() throws Exception {
        if (window != null) {
            edt(() -> {
                content.disposeTabDocking();
                window.dispose();
                overlay.dispose();
            });
        }
    }

    private static void edt(Runnable r) throws Exception {
        SwingUtilities.invokeAndWait(r);
    }

    private static void showWindow() throws Exception {
        edt(() -> {
            overlay.setPassThroughEnabled(false);
            overlay.setVisible(false);
            window.attachContent();
            window.setVisible(true);
            window.validate();
        });
        edt(() -> { });
    }

    private static void showOverlay(MouseInteractionMode mode) throws Exception {
        edt(() -> {
            window.setVisible(false);
            overlay.add(content, BorderLayout.CENTER);
            overlay.setMouseInteractionMode(mode, false);
            overlay.setFocusableWindowState(false);
            overlay.setVisible(true);
            overlay.validate();
        });
        edt(() -> { });
    }

    private static RockHoundTour open() throws Exception {
        RockHoundTour.open();
        edt(() -> { });
        return RockHoundTour.current();
    }

    private static void goTo(RockHoundTour tour, String id) throws Exception {
        for (int i = 0; i < 20 && !tour.steps().get(tour.index()).id().equals(id); i++) {
            edt(() -> tour.card().nextButton().doClick());
        }
        assertEquals(id, tour.steps().get(tour.index()).id());
    }

    private static int exStyle(Window w) {
        return User32.INSTANCE.GetWindowLong(new HWND(Native.getWindowPointer(w)), WinUser.GWL_EXSTYLE);
    }

    private static List<String> tabOrder(EliteOverlayTabbedPane tabs) {
        List<String> order = new ArrayList<>();
        for (Component c : tabs.getTabStrip().getComponents()) {
            order.add(tabs.cardNameForTabButton((JButton) c) + c.isVisible());
        }
        return order;
    }

    @Test
    void walksThroughInTheWindowAndChangesNothing() throws Exception {
        showWindow();
        EliteOverlayTabbedPane tabs = content.getTabbedPane();
        List<String> order = tabOrder(tabs);
        String selected = tabs.getVisibleCardName();
        Map<String, String> prefs = MemoryPreferencesFactory.contents();

        RockHoundTour tour = open();
        assertNotNull(tour);
        assertSame(window, tour.card().getOwner());
        assertEquals(8, tour.steps().size());
        for (int i = 0; i < 8; i++) {
            assertEquals(i, tour.index());
            assertFalse(tour.shownHighlights().isEmpty(), "step " + i + " points at nothing");
            Rectangle card = tour.card().getBounds();
            assertTrue(SCREEN.contains(card), card.toString());
            for (TourHighlight h : tour.shownHighlights()) {
                assertFalse(card.intersects(new Rectangle(h.getLocationOnScreen(), h.getSize())), "step " + i);
            }
            edt(() -> tour.card().nextButton().doClick());
        }
        assertNull(RockHoundTour.current(), "Done closes the tour");
        assertTrue(tour.shownHighlights().isEmpty());
        assertEquals(order, tabOrder(tabs));
        assertEquals(selected, tabs.getVisibleCardName());
        assertEquals(prefs, MemoryPreferencesFactory.contents());
    }

    @Test
    void skipAndBackWork() throws Exception {
        showWindow();
        RockHoundTour tour = open();
        assertFalse(tour.card().backButton().isEnabled());
        edt(() -> tour.card().nextButton().doClick());
        edt(() -> tour.card().backButton().doClick());
        assertEquals(0, tour.index());
        TourCard card = tour.card();
        edt(() -> card.skipButton().doClick());
        assertNull(RockHoundTour.current());
        assertFalse(card.isDisplayable());
        assertNotEquals(tour, open(), "it can be opened again");
    }

    @Test
    void cardTakesClicksAndNoFocusWhileTheOverlayPassesClicksThrough() throws Exception {
        assumeTrue(WindowsNativeMousePassThrough.isWindows());
        showOverlay(MouseInteractionMode.FULL_PASS_THROUGH);
        RockHoundTour tour = open();
        edt(() -> overlay.reapplyNativeMousePassThroughIfEnabled());
        edt(() -> {
            assertNotEquals(0, exStyle(overlay) & WinUser.WS_EX_TRANSPARENT, "the overlay itself is click-through");
            assertEquals(0, exStyle(tour.card()) & WinUser.WS_EX_TRANSPARENT, "the card must take clicks");
            assertNotEquals(0, exStyle(tour.card()) & 0x08000000, "WS_EX_NOACTIVATE: the game keeps the focus");
            assertEquals(255, tour.card().getBackground().getAlpha());
            BufferedImage image = new BufferedImage(tour.card().getWidth(), tour.card().getHeight(),
                    BufferedImage.TYPE_INT_ARGB);
            tour.card().getRootPane().paint(image.getGraphics());
            for (int y = 0; y < image.getHeight(); y++) {
                for (int x = 0; x < image.getWidth(); x++) {
                    assertEquals(255, image.getRGB(x, y) >>> 24, "see-through pixel at " + x + "," + y);
                }
            }
        });
    }

    @Test
    void highlightTakesNoMouseEvents() throws Exception {
        showOverlay(MouseInteractionMode.SELECTIVE);
        RockHoundTour tour = open();
        goTo(tour, "SYSTEM");
        edt(() -> {
            JButton tab = content.getTabbedPane().getTabButton("SYSTEM");
            java.awt.Point p = SwingUtilities.convertPoint(tab, tab.getWidth() / 2, tab.getHeight() / 2,
                    overlay.getLayeredPane());
            assertTrue(tour.shownHighlights().get(0).getBounds().contains(p));
            assertSame(tab, SwingUtilities.getDeepestComponentAt(overlay.getLayeredPane(), p.x, p.y));
        });
    }

    @Test
    void carriesOnWhenTheWindowModeChanges() throws Exception {
        showWindow();
        RockHoundTour tour = open();
        goTo(tour, "window");
        showOverlay(MouseInteractionMode.FULL_PASS_THROUGH);
        edt(tour::refresh);
        assertSame(overlay, tour.card().getOwner());
        assertTrue(tour.card().isVisible());
        assertEquals("window", tour.steps().get(tour.index()).id());
        assertTrue(tour.steps().get(tour.index()).body().contains("go through to the game"));
        assertSame(overlay, SwingUtilities.getWindowAncestor(tour.shownHighlights().get(0)));
        showWindow();
        edt(tour::refresh);
        assertSame(window, tour.card().getOwner());
        edt(() -> tour.card().nextButton().doClick());
        assertNull(RockHoundTour.current());
    }

    @Test
    void followsHiddenAndDetachedTabs() throws Exception {
        showWindow();
        EliteOverlayTabbedPane tabs = content.getTabbedPane();
        JButton route = tabs.getTabButton("ROUTE");
        JButton system = tabs.getTabButton("SYSTEM");
        JPanel strip = tabs.getTabStrip();
        FloatingTabFrame[] floating = new FloatingTabFrame[1];
        RockHoundTour tour = open();
        try {
            edt(() -> {
                route.setVisible(false);
                floating[0] = new FloatingTabFrame("float-test");
                floating[0].setBounds(-18_950, 60, 400, 400);
                floating[0].setFocusableWindowState(false);
                floating[0].getTabStrip().add(system);
                floating[0].setVisible(true);
                floating[0].validate();
                tour.refresh();
            });
            assertTrue(tour.steps().stream().noneMatch(s -> s.id().equals("ROUTE")));
            goTo(tour, "SYSTEM");
            assertSame(floating[0], SwingUtilities.getWindowAncestor(tour.shownHighlights().get(0)));
        } finally {
            edt(() -> {
                RockHoundTour.close();
                route.setVisible(true);
                strip.add(system, 1);
                strip.revalidate();
                floating[0].dispose();
            });
        }
    }

    @Test
    void narrowWindowScrollsToTheTabAndBack() throws Exception {
        showWindow();
        try {
            edt(() -> {
                window.setSize(260, 600);
                window.validate();
            });
            javax.swing.JViewport view = (javax.swing.JViewport) content.getTabbedPane().getTabStrip().getParent();
            java.awt.Point before = view.getViewPosition();
            RockHoundTour tour = open();
            goTo(tour, "more-tabs");
            assertFalse(tour.shownHighlights().isEmpty());
            assertNotEquals(before, view.getViewPosition());
            edt(RockHoundTour::close);
            assertEquals(before, view.getViewPosition());
        } finally {
            edt(() -> {
                window.setSize(620, 600);
                window.validate();
            });
        }
    }

    @Test
    void tourButtonOpensTheTour() throws Exception {
        showWindow();
        TourButton button = new TourButton();
        edt(() -> button.dispatchEvent(new java.awt.event.MouseEvent(button, java.awt.event.MouseEvent.MOUSE_CLICKED,
                0, 0, 5, 5, 1, false, java.awt.event.MouseEvent.BUTTON1)));
        assertNotNull(RockHoundTour.current());
    }
}
