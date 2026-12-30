package org.dce.ed;

import java.awt.Component;
import java.awt.Dimension;
import java.awt.Frame;
import java.awt.KeyboardFocusManager;
import java.awt.HeadlessException;
import java.awt.IllegalComponentStateException;
import java.awt.MouseInfo;
import java.awt.Point;
import java.awt.PointerInfo;
import java.awt.Rectangle;
import java.awt.Window;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Properties;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.prefs.Preferences;

import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

import java.time.LocalTime;

import org.dce.ed.exec.ExecShortcutKeyDispatch;
import org.dce.ed.exec.ExecTriggerService;
import org.dce.ed.exobiology.scan.GenusScanService;
import org.dce.ed.logreader.JournalImportVersion;
import org.dce.ed.logreader.RescanJournalsMain;
import org.dce.ed.tts.PollyTtsCached;
import org.dce.ed.tts.TtsSprintf;
import org.dce.ed.tts.VoicePackManager;
import org.dce.ed.ui.ConsoleMonitor;
import org.dce.ed.ui.StartupSplashOverlay;
import org.dce.ed.util.OverlayAppRestart;
import org.dce.ed.util.AppIconUtil;
import org.dce.ed.util.EliteWindowFocus;
import org.dce.ed.util.WindowsNativeTopmost;
import org.dce.ed.util.GithubMsiUpdater;
import org.dce.ed.util.OverlayFocusAlwaysOnTop;
import org.dce.ed.util.OverlayForegroundPolicy;

import com.github.kwhat.jnativehook.GlobalScreen;
import com.github.kwhat.jnativehook.NativeHookException;
import com.github.kwhat.jnativehook.NativeInputEvent;
import com.github.kwhat.jnativehook.keyboard.NativeKeyListener;
import com.github.kwhat.jnativehook.mouse.NativeMouseWheelEvent;
import com.github.kwhat.jnativehook.mouse.NativeMouseWheelListener;
import com.github.kwhat.jnativehook.mouse.NativeMouseEvent;
import com.github.kwhat.jnativehook.mouse.NativeMouseMotionListener;

public class EliteDangerousOverlay implements NativeKeyListener, NativeMouseWheelListener, NativeMouseMotionListener {

    private static final String PREF_WINDOW_X = "windowX";
    private static final String PREF_WINDOW_Y = "windowY";
    private static final String PREF_WINDOW_WIDTH = "windowWidth";
    private static final String PREF_WINDOW_HEIGHT = "windowHeight";
    public static String clientKey = "EDO";

    private static final String MAVEN_GROUP_ID = "org.dce";
    private static final String MAVEN_ARTIFACT_ID = "EliteDangerousOverlay";
    private static final PendingActivation INSTANCE_ACTIVATION = new PendingActivation();

    private static SingleInstanceCoordinator singleInstanceCoordinator;

    private final Preferences prefs;

    private final OverlayContentPanel contentPanel;
    private final OverlayFrame passThroughFrame;
    private final DecoratedOverlayDialog decoratedDialog;

    private volatile boolean passThroughMode;

    /** Carries maximized / monitor-filling presentation across pass-through ↔ decorated toggles. */
    private boolean overlayWindowMaximized;

    private static final String PREF_START_IN_PASSTHROUGH = "overlay.startInPassThrough";

    private OverlayFocusAlwaysOnTop focusAlwaysOnTop;

    
    public EliteDangerousOverlay() {
        // Apply theme prefs BEFORE constructing any UI components, so everything is styled consistently.
        OverlayPreferences.applyThemeToEdoUi();

        this.prefs = Preferences.userNodeForPackage(EliteDangerousOverlay.class);
        this.passThroughMode = prefs.getBoolean(PREF_START_IN_PASSTHROUGH, false);
        OverlayPreferences.setPassThroughWindowActive(this.passThroughMode);
        this.contentPanel = new OverlayContentPanel(OverlayPreferences::isOverlayFullMousePassThrough);

        this.passThroughFrame = new OverlayFrame(contentPanel);

        this.decoratedDialog = new DecoratedOverlayDialog(passThroughFrame, contentPanel, clientKey);
        this.decoratedDialog.setPersistenceDelegate(passThroughFrame);
        this.decoratedDialog.setOnRequestSwitchToPassThrough(() -> SwingUtilities.invokeLater(() -> setPassThroughMode(true)));

        AppIconUtil.applyAppIcon(passThroughFrame, AppIconUtil.APP_ICON_RESOURCE);
        // Normal interactive startup check (dialog-based).
        GithubMsiUpdater.checkForUpdatesOnStartup(passThroughFrame);
        // Background check for status bar hint (immediate).
        GithubMsiUpdater.checkForStatusBar(passThroughFrame,
            result -> {
                if (result != null) {
                    passThroughFrame.setUpdateAvailableVersion(result.latestVersion);
                }
            });

        // Periodic background check every 20 minutes on the clock (00, 20, 40).
        startPeriodicUpdateChecks();
    }

    private void startPeriodicUpdateChecks() {
        // Fire once per minute; only actually hit GitHub at minutes 0, 20, 40.
        final int[] lastMinuteChecked = { -1 };
        Timer t = new Timer(60_000, e -> {
            LocalTime now = LocalTime.now();
            int minute = now.getMinute();
            if (minute % 20 != 0) {
                return;
            }
            if (minute == lastMinuteChecked[0]) {
                return;
            }
            lastMinuteChecked[0] = minute;
            GithubMsiUpdater.checkForStatusBar(passThroughFrame,
                result -> {
                    if (result != null) {
                        passThroughFrame.setUpdateAvailableVersion(result.latestVersion);
                    }
                });
        });
        t.setRepeats(true);
        t.setInitialDelay(60_000);
        t.start();
    }

    public static void main(String[] args) throws IOException {

        Path instanceDirectory = Path.of(System.getProperty("user.home", "."), ".edo");
        var coordinator = SingleInstanceCoordinator.takeOver(instanceDirectory,
                EliteDangerousOverlay::onInstanceRequest, SingleInstanceCoordinator.TAKE_OVER_WAIT_MILLIS);
        if (coordinator.isEmpty()) {
            // An older version does not exit when asked: show that one instead.
            System.err.println("[RockHound] The RockHound that is already running did not exit.");
            SingleInstanceCoordinator.activateRunning(instanceDirectory);
            return;
        }
        singleInstanceCoordinator = coordinator.get();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                singleInstanceCoordinator.close();
            } catch (IOException e) {
                System.err.println("[RockHound] Could not release the instance lock: " + e.getMessage());
            }
        }, "rockhound-instance-shutdown"));

        System.out.println("EDO Overlay version: " + getAppVersion());

        ConsoleMonitor consoleMonitor = ConsoleMonitor.getInstance(1000);
        consoleMonitor.redirectOutput();

        System.setProperty("awt.useSystemAAFontSettings", "on");
        System.setProperty("swing.aatext", "true");

        boolean forceFull = JournalImportVersion.isStale();
        if (forceFull) {
            System.out.println("[EDO] Journal import version bumped to "
                    + JournalImportVersion.VERSION
                    + " (or unset); forcing full journal rescan with progress UI...");
            SwingUtilities.invokeLater(() -> OverlayToolsLaunchers.rescanJournalFullAtStartup(
                    EliteDangerousOverlay::finishStartupAfterJournalImport));
            return;
        }

        try {
            RescanJournalsMain.rescanJournals(false);
        } catch (Exception e) {
            e.printStackTrace();
        }

        SwingUtilities.invokeLater(EliteDangerousOverlay::finishStartupAfterJournalImport);
    }

    /** After optional full import: journal-dir warning, then construct and start the overlay. */
    private static void finishStartupAfterJournalImport() {
        if (!OverlayPreferences.isJournalDirectoryAvailable(clientKey)) {
            JOptionPane.showMessageDialog(null,
                "Elite Dangerous journal directory was not found.\n\n"
                + "The overlay will start without live journal data. You can still use features that don't require the game (e.g. route planning).\n\n"
                + "To use journal features, install Elite Dangerous or set a custom journal path in Settings.",
                "Journal directory not found",
                JOptionPane.WARNING_MESSAGE);
        }
        EliteDangerousOverlay app = new EliteDangerousOverlay();
        app.start();
        runningApp = app;
        INSTANCE_ACTIVATION.register(() -> SwingUtilities.invokeLater(app::bringRunningInstanceToFront));
    }

    private static volatile EliteDangerousOverlay runningApp;
    /** An instance that cannot close normally in this time is ended, so that the new one can start. */
    private static final long EXIT_LIMIT_MILLIS = 10_000L;

    private static void onInstanceRequest(SingleInstanceCoordinator.Request request) {
        // No switch: javac puts its table in a class of its own, which is gone when Eclipse has rebuilt meanwhile.
        if (request == SingleInstanceCoordinator.Request.EXIT) {
            exitForNewInstance();
        } else if (request == SingleInstanceCoordinator.Request.ACTIVATE) {
            INSTANCE_ACTIVATION.request();
        } else if (request == SingleInstanceCoordinator.Request.RESTART) {
            EliteDangerousOverlay app = runningApp;
            if (app != null) {
                SwingUtilities.invokeLater(app::restart);
            }
        }
    }

    private static void exitForNewInstance() {
        Thread.ofPlatform().daemon().name("rockhound-exit-limit").start(() -> {
            try {
                Thread.sleep(EXIT_LIMIT_MILLIS);
            } catch (InterruptedException e) {
                return;
            }
            Runtime.getRuntime().halt(0);
        });
        EliteDangerousOverlay app = runningApp;
        if (app == null) {
            // Still starting: there is nothing to save.
            Thread.ofPlatform().daemon().name("rockhound-exit").start(() -> System.exit(0));
            return;
        }
        SwingUtilities.invokeLater(() -> {
            try {
                OverlayAppRestart.persist(app.activeWindow());
            } finally {
                System.exit(0);
            }
        });
    }

    private void restart() {
        try {
            OverlayAppRestart.restart(activeWindow());
        } catch (IOException e) {
            System.err.println("[RockHound] Could not restart: " + e.getMessage());
        }
    }

    private Window activeWindow() {
        return passThroughMode ? passThroughFrame : decoratedDialog;
    }

    private void bringRunningInstanceToFront() {
        Window window = activeWindow();
        if (window instanceof Frame frame) {
            frame.setExtendedState(frame.getExtendedState() & ~Frame.ICONIFIED);
        }
        forceWindowToFront(window);
    }

    private static String getAppVersion() {
        // 1) If you set Implementation-Version in the manifest, this will be populated.
        try {
            String v = EliteDangerousOverlay.class.getPackage().getImplementationVersion();
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        } catch (Exception ignored) {
        }

        // 2) Maven embeds pom.properties inside the JAR.
        String pomPropsPath = "/META-INF/maven/" + MAVEN_GROUP_ID + "/" + MAVEN_ARTIFACT_ID + "/pom.properties";
        try (InputStream in = EliteDangerousOverlay.class.getResourceAsStream(pomPropsPath)) {
            if (in == null) {
                return "(unknown)";
            }
            Properties props = new Properties();
            props.load(in);
            String v = props.getProperty("version");
            if (v == null || v.isBlank()) {
                return "(unknown)";
            }
            return v.trim();
        } catch (Exception ignored) {
            return "(unknown)";
        }
    }

    private void start() {
        if (passThroughMode) {
            // Start directly in pass-through frame mode.
            overlayWindowMaximized = OverlayFrame.isPassThroughMaximizedStored();
            passThroughFrame.prepareForShow(true);
            passThroughFrame.showOverlay();
            if (overlayWindowMaximized) {
                applyOverlayWindowMaximized(passThroughFrame);
            }
            prewarmDecoratedDialog();
            StartupSplashOverlay.install(passThroughFrame);
        } else {
            // Start directly in decorated non-pass-through mode (no startup mode flip).
            overlayWindowMaximized = OverlayFrame.isDecoratedMaximizedStored();
            Rectangle bounds = OverlayFrame.readDecoratedStoredBounds();
            passThroughFrame.setPassThroughEnabled(false);
            passThroughFrame.setVisible(false);

            decoratedDialog.setBounds(bounds);
            decoratedDialog.attachContent();
            passThroughFrame.setRightStatusListener(decoratedDialog::setRightStatusText);
            passThroughFrame.refreshRightStatusDisplay();
            decoratedDialog.showThemedWhenReady(() -> {
                if (overlayWindowMaximized) {
                    applyOverlayWindowMaximized(decoratedDialog);
                }
                decoratedDialog.toFront();
                StartupSplashOverlay.install(decoratedDialog);
            });
        }

        // Save bounds and clean up on close
        passThroughFrame.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                try {
                    if (focusAlwaysOnTop != null) {
                        focusAlwaysOnTop.stop();
                    }
                    if (contentPanel != null) {
                        contentPanel.disposeTabDocking();
                    }
                    GlobalScreen.removeNativeMouseWheelListener(EliteDangerousOverlay.this);
                    GlobalScreen.removeNativeMouseMotionListener(EliteDangerousOverlay.this);
                    GlobalScreen.unregisterNativeHook();
                } catch (NativeHookException ex) {
                    ex.printStackTrace();
                }
            }
        });

        // Quiet JNativeHook logging
        Logger logger = Logger.getLogger(GlobalScreen.class.getPackage().getName());
        logger.setLevel(Level.WARNING);
        logger.setUseParentHandlers(false);

        try {
            GlobalScreen.registerNativeHook();
        } catch (NativeHookException ex) {
            ex.printStackTrace();
            return;
        }

        Window voicePackHost = passThroughMode ? passThroughFrame : decoratedDialog;
        PollyTtsCached.setSpeechDialogParentWindow(voicePackHost);
        PollyTtsCached.setSpeechCacheMissBannerReporter(passThroughFrame::setSpeechCacheMissBanner);

        GlobalScreen.addNativeKeyListener(this);
        GlobalScreen.addNativeMouseWheelListener(this);
        GlobalScreen.addNativeMouseMotionListener(this);
        TtsSprintf ttsSprintf = new TtsSprintf(new PollyTtsCached());
        ttsSprintf.speakf("Welcome commander");
        
//        ttsSprintf.speakf("hundred");

//        ttsSprintf.speakf("{n} signals on planetary body {body}",
//                Integer.valueOf(12),
//                "A 1",
//                Long.valueOf(12_300_000L));
        
        SwingUtilities.invokeLater(() -> VoicePackManager.checkAutoVoicePackOnStartup(voicePackHost));

        focusAlwaysOnTop = new OverlayFocusAlwaysOnTop(this::syncFocusAlwaysOnTop);
        focusAlwaysOnTop.start();

        if (!EdoTestFlags.isolateUi()) {
            GenusScanService.start(OverlayPreferences.resolveJournalDirectory(clientKey),
                    passThroughFrame::announceGenusScan);
            SetupGuide.showAtStartup(voicePackHost);
        }
    }

    /**
     * Overlay / float windows stay always-on-top only while Elite is foreground.
     * Decorated (non-overlay) mode additionally requires the always-on-top preference.
     */
    private void syncFocusAlwaysOnTop() {
        boolean overlayContextForeground = OverlayForegroundPolicy.keepOverlayTopmost(
                EliteWindowFocus.isEliteForeground(),
                EliteWindowFocus.isCurrentProcessForeground());
        applyAlwaysOnTop(passThroughFrame, overlayContextForeground);
        applyAlwaysOnTop(decoratedDialog,
                overlayContextForeground && OverlayPreferences.isNonOverlayAlwaysOnTop());
        var docking = contentPanel != null ? contentPanel.getTabDockingController() : null;
        if (docking != null) {
            docking.setFloatingAlwaysOnTop(overlayContextForeground);
        }
    }

    private static void applyAlwaysOnTop(Window w, boolean alwaysOnTop) {
        WindowsNativeTopmost.apply(w, alwaysOnTop);
    }

    private void setPassThroughMode(boolean enablePassThrough) {
    	if (this.passThroughMode == enablePassThrough) {
    		return;
    	}

    	java.awt.Window fromWindow = this.passThroughMode ? passThroughFrame : decoratedDialog;
    	java.awt.Window toWindow = enablePassThrough ? passThroughFrame : decoratedDialog;

    	overlayWindowMaximized = OverlayFrame.isWindowMaximizedOrFullScreen(fromWindow);

    	Rectangle captured = captureWindowOuterRect(fromWindow);
    	if (captured == null) {
    		captured = new Rectangle(fromWindow.getBounds());
    	}
    	if (overlayWindowMaximized) {
    		Rectangle screen = OverlayFrame.monitorBoundsForWindow(fromWindow);
    		if (screen != null) {
    			captured = new Rectangle(screen);
    		}
    	}
    	if (this.passThroughMode) {
    		OverlayFrame.setPassThroughMaximizedStored(overlayWindowMaximized);
    		if (!overlayWindowMaximized) {
    			OverlayFrame.persistPassThroughBoundsRectangle(captured);
    		}
    	} else {
    		OverlayFrame.setDecoratedMaximizedStored(overlayWindowMaximized);
    		if (!overlayWindowMaximized) {
    			OverlayFrame.persistDecoratedBoundsRectangle(captured);
    		}
    	}
    	// Always take outer size from the window we are leaving. Merging with a stored size could keep an
    	// inflated getBounds() from the other host (pass-through often reports slightly larger on Windows).
    	final Rectangle outerBounds = new Rectangle(captured);
    	final Point sourceWindowTopLeft = new Point(outerBounds.x, outerBounds.y);
    	final boolean switchingToMaximized = overlayWindowMaximized;

    	// Horizontal: align shared content. Vertical: pin to source window top (content-based dy is unreliable
    	// across decorated caption+menu vs undecorated custom title bar — fixes pass-through "dropping" down).
    	Rectangle contentScreenBefore = captureContentPanelScreenRect();

    	if (contentPanel.getParent() != null) {
    		contentPanel.getParent().remove(contentPanel);
    	}

    	if (enablePassThrough) {
    		// Prepare pass-through frame fully before showing.
    		passThroughFrame.setBounds(outerBounds);
    		// Add content before pass-through styling so layout / background apply to the full hierarchy.
    		passThroughFrame.add(contentPanel, java.awt.BorderLayout.CENTER);
    		passThroughFrame.prepareForShow(true);
    		passThroughFrame.setRightStatusListener(null);
    		passThroughFrame.refreshRightStatusDisplay();
    		passThroughFrame.applyOverlayBackgroundFromPreferences(passThroughFrame.isPassThroughEnabled());
    		passThroughFrame.applyUiFontPreferences();
    		passThroughFrame.validate();
    		passThroughFrame.repaint();
    		passThroughFrame.setVisible(true);
    		passThroughFrame.toFront();
    		passThroughFrame.requestFocus();
    		fromWindow.setVisible(false);
    		scheduleStabilizeWindowBounds(
                    passThroughFrame, outerBounds, contentScreenBefore, sourceWindowTopLeft, switchingToMaximized);
    	} else {
    		// Prepare decorated dialog fully while hidden, then show once.
    		passThroughFrame.setPassThroughEnabled(false);
    		passThroughFrame.setVisible(false);

    		decoratedDialog.setBounds(outerBounds);
    		decoratedDialog.attachContent();
    		passThroughFrame.setRightStatusListener(decoratedDialog::setRightStatusText);
    		passThroughFrame.refreshRightStatusDisplay();
    		decoratedDialog.prepareForShow();
    		decoratedDialog.showTransitionShield();
    		decoratedDialog.setVisible(true);
            // Keep pass-through frame on top until decorated is fully ready.
            passThroughFrame.toFront();
    		javax.swing.SwingUtilities.invokeLater(() -> {
                decoratedDialog.toFront();
                decoratedDialog.requestFocus();
                fromWindow.setVisible(false);
                if (switchingToMaximized) {
                    applyOverlayWindowMaximized(decoratedDialog);
                    decoratedDialog.hideTransitionShield();
                    OverlayFrame.setDecoratedMaximizedStored(true);
                    return;
                }
                Rectangle applied = stabilizeOverlayWindowBounds(
                        decoratedDialog, outerBounds, contentScreenBefore, sourceWindowTopLeft);
                javax.swing.SwingUtilities.invokeLater(() -> {
                    reapplyFixedOverlayBounds(decoratedDialog, applied);
                    Rectangle afterContent = matchContentPanelSizeOnce(decoratedDialog, contentScreenBefore);
                    Rectangle finalRect = afterContent != null ? afterContent : applied;
                    reapplyFixedOverlayBounds(decoratedDialog, finalRect);
                    decoratedDialog.hideTransitionShield();
                    OverlayFrame.persistDecoratedBoundsRectangle(OverlayFrame.windowOuterRectangle(decoratedDialog));
                    OverlayFrame.setDecoratedMaximizedStored(false);
                });
    		});
    	}

    	// 5) Final state.
    	this.passThroughMode = enablePassThrough;
        OverlayPreferences.setPassThroughWindowActive(enablePassThrough);
        prefs.putBoolean(PREF_START_IN_PASSTHROUGH, enablePassThrough);

    	// If we're switching to the decorated window, make sure pass-through is disabled.
    	if (!enablePassThrough) {
    		passThroughFrame.setPassThroughEnabled(false);
    	    forceWindowToFront(toWindow);
    	}

        if (focusAlwaysOnTop != null) {
            focusAlwaysOnTop.refresh();
        }

        PollyTtsCached.setSpeechDialogParentWindow(toWindow);
    }

    /**
     * Outer window bounds for mode switching. Position from {@link Window#getLocationOnScreen()}; width and
     * height from {@link Window#getBounds()} so they match {@link Window#setBounds(int, int, int, int)} semantics
     * (getWidth/getHeight can disagree slightly on some Windows DPI paths).
     */
    private static Rectangle captureWindowOuterRect(Window w) {
        if (w == null || !w.isShowing()) {
            return null;
        }
        try {
            Point loc = w.getLocationOnScreen();
            Rectangle b = w.getBounds();
            return new Rectangle(loc.x, loc.y, b.width, b.height);
        } catch (IllegalComponentStateException e) {
            return null;
        }
    }

    /**
     * Screen-space bounds of the shared {@link OverlayContentPanel} before it is reparented.
     * Used to keep the overlay content from drifting when swapping between decorated and pass-through hosts.
     */
    private Rectangle captureContentPanelScreenRect() {
        if (contentPanel == null || !contentPanel.isShowing()) {
            return null;
        }
        try {
            Point p = contentPanel.getLocationOnScreen();
            return new Rectangle(p.x, p.y, contentPanel.getWidth(), contentPanel.getHeight());
        } catch (IllegalComponentStateException e) {
            return null;
        }
    }

    /**
     * Re-applies the intended outer frame rectangle and nudges the window so the shared content panel
     * matches its pre-switch horizontal position; vertical position uses {@code sourceWindowTopLeft.y} so
     * the window stays flush with the same screen edge as before the switch (decorated vs undecorated chrome
     * makes content-based vertical delta unreliable).
     *
     * @return the final bounds applied (caller may re-apply the same rectangle later without recomputing).
     */
    private Rectangle stabilizeOverlayWindowBounds(
            Window w,
            Rectangle outerBounds,
            Rectangle contentBefore,
            Point sourceWindowTopLeft) {
        if (w == null || outerBounds == null) {
            return null;
        }
        w.setBounds(outerBounds);
        int x = outerBounds.x;
        int y = outerBounds.y;
        if (contentBefore != null && contentPanel != null) {
            try {
                if (contentPanel.isShowing()) {
                    Point p = contentPanel.getLocationOnScreen();
                    int dx = contentBefore.x - p.x;
                    x = w.getX() + dx;
                    y = (sourceWindowTopLeft != null) ? sourceWindowTopLeft.y : w.getY() + (contentBefore.y - p.y);
                }
            } catch (IllegalComponentStateException ignored) {
            }
        }
        int targetWidth = outerBounds.width;
        int targetHeight = outerBounds.height;
        w.setBounds(x, y, targetWidth, targetHeight);
        Rectangle applied = new Rectangle(x, y, targetWidth, targetHeight);
        enforceIntendedOuterSize(w, applied.x, applied.y, applied.width, applied.height);
        return applied;
    }

    /** Re-applies a fixed rectangle without remeasuring content (avoids feedback loops / visible pulsing). */
    private static void reapplyFixedOverlayBounds(Window w, Rectangle r) {
        if (w == null || r == null) {
            return;
        }
        w.setBounds(r);
        enforceIntendedOuterSize(w, r.x, r.y, r.width, r.height);
    }

    /**
     * After reparenting, the two hosts reserve different space for chrome (OS title/menu vs custom title bar).
     * Matching outer bounds alone therefore leaves the shared content panel a different size. This runs
     * <strong>once</strong> per toggle: grow or shrink the outer window so the content panel matches the
     * pre-switch width/height from {@code contentBefore}. Not repeated on timers (avoids pulsing).
     */
    private Rectangle matchContentPanelSizeOnce(Window w, Rectangle contentBefore) {
        if (w == null || contentBefore == null || contentPanel == null) {
            return null;
        }
        if (!contentPanel.isShowing()) {
            return null;
        }
        try {
            int cw = contentPanel.getWidth();
            int ch = contentPanel.getHeight();
            if (cw < 2 || ch < 2) {
                return null;
            }
            int dw = contentBefore.width - cw;
            int dh = contentBefore.height - ch;
            if (dw == 0 && dh == 0) {
                return new Rectangle(w.getBounds());
            }
            int nw = w.getWidth() + dw;
            int nh = w.getHeight() + dh;
            Dimension min = w.getMinimumSize();
            nw = Math.max(nw, min.width);
            nh = Math.max(nh, min.height);
            int x = w.getX();
            int y = w.getY();
            w.setBounds(x, y, nw, nh);
            enforceIntendedOuterSize(w, x, y, nw, nh);
            return new Rectangle(x, y, nw, nh);
        } catch (IllegalComponentStateException e) {
            return new Rectangle(w.getBounds());
        }
    }

    /**
     * Re-applies size if the window manager reported a larger frame than we requested (common for layered
     * undecorated windows on Windows).
     */
    private static void enforceIntendedOuterSize(Window w, int x, int y, int width, int height) {
        if (w == null) {
            return;
        }
        if (w.getWidth() != width || w.getHeight() != height) {
            w.setBounds(x, y, width, height);
        }
    }

    /**
     * One compute pass on the EDT, then optional fixed re-applies (same pixels) for layered-window settle.
     * Retries must not call {@link #stabilizeOverlayWindowBounds} again — remeasuring content after each
     * {@code setBounds} caused width/height feedback and visible pulsing.
     */
    private void scheduleStabilizeWindowBounds(
            Window w,
            Rectangle outerBounds,
            Rectangle contentBefore,
            Point sourceWindowTopLeft,
            boolean maximized) {
        if (maximized) {
            SwingUtilities.invokeLater(() -> {
                applyOverlayWindowMaximized(w);
                if (w instanceof OverlayFrame pt) {
                    pt.reapplyNativeMousePassThroughIfEnabled();
                    OverlayFrame.setPassThroughMaximizedStored(true);
                }
            });
            return;
        }
        SwingUtilities.invokeLater(() -> {
            Rectangle applied = stabilizeOverlayWindowBounds(w, outerBounds, contentBefore, sourceWindowTopLeft);
            if (applied == null) {
                return;
            }
            SwingUtilities.invokeLater(() -> {
                reapplyFixedOverlayBounds(w, applied);
                Rectangle afterContent = matchContentPanelSizeOnce(w, contentBefore);
                Rectangle finalRect = afterContent != null ? afterContent : applied;
                reapplyFixedOverlayBounds(w, finalRect);
                Timer t = new Timer(120, e -> {
                    ((Timer) e.getSource()).stop();
                    reapplyFixedOverlayBounds(w, finalRect);
                    if (w instanceof OverlayFrame pt) {
                        pt.reapplyNativeMousePassThroughIfEnabled();
                        OverlayFrame.persistPassThroughBoundsRectangle(OverlayFrame.windowOuterRectangle(pt));
                        OverlayFrame.setPassThroughMaximizedStored(false);
                    }
                });
                t.setRepeats(false);
                t.start();
            });
        });
    }

    /**
     * Restores OS maximized state on the decorated window, or fills the monitor for the undecorated pass-through
     * frame (which has no maximize button).
     */
    private void applyOverlayWindowMaximized(Window w) {
        if (w == null || !overlayWindowMaximized) {
            return;
        }
        if (w instanceof DecoratedOverlayDialog decorated) {
            decorated.setExtendedState((decorated.getExtendedState() & ~Frame.ICONIFIED) | Frame.MAXIMIZED_BOTH);
            return;
        }
        Rectangle screen = OverlayFrame.monitorBoundsForWindow(w);
        if (screen != null) {
            w.setBounds(screen);
        }
    }

    // Global key listener: configurable hotkey toggles undecorated overlay vs normal decorated window.
    // (Mouse pass-through itself is the title-bar toggle on OverlayFrame.)
    @Override
    public void nativeKeyPressed(com.github.kwhat.jnativehook.keyboard.NativeKeyEvent e) {
        int toggleKey = OverlayPreferences.getPassThroughToggleKeyCode();
        if (toggleKey > 0 && e.getKeyCode() == toggleKey) {
            SwingUtilities.invokeLater(() -> setPassThroughMode(!passThroughMode));
            return;
        }

        int nextTabKey = OverlayPreferences.getNextShownTabKeyCode();
        if (nextTabKey > 0 && e.getKeyCode() == nextTabKey) {
            SwingUtilities.invokeLater(() -> {
                EliteOverlayTabbedPane tp = (contentPanel == null) ? null : contentPanel.getTabbedPane();
                if (tp != null) {
                    tp.selectNextVisibleTab();
                }
            });
            return;
        }

        int scanKey = OverlayPreferences.getGenusScanKeyCode();
        if (scanKey > 0 && e.getKeyCode() == scanKey) {
            GenusScanService.requestScan();
        }

        if (shouldDispatchExecShortcutKeys()) {
            ExecTriggerService exec = passThroughFrame.getExecTriggerService();
            if (exec != null) {
                exec.onShortcutKeyPressed(e.getKeyCode());
            }
        }
    }

    boolean shouldDispatchExecShortcutKeys() {
        Component focus = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
        return ExecShortcutKeyDispatch.shouldDispatch(
                EliteWindowFocus.isEliteForeground(),
                overlayHasKeyboardFocus(),
                focus);
    }

    private boolean overlayHasKeyboardFocus() {
        Component focus = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
        if (focus == null) {
            return false;
        }
        Window focusedWindow = SwingUtilities.getWindowAncestor(focus);
        return focusedWindow == passThroughFrame || focusedWindow == decoratedDialog;
    }
    private static void forceWindowToFront(java.awt.Window w) {
        if (w == null) {
            return;
        }

        try {
            // Make sure native peer exists before messing with z-order
            if (!w.isDisplayable()) {
                w.addNotify();
            }

            // "Kick" it above fullscreen/borderless windows, then restore.
            boolean wasAot = w.isAlwaysOnTop();
            w.setAlwaysOnTop(true);
            w.setVisible(true);
            w.toFront();
            w.requestFocus();

            // Restore user's expected behavior (not always-on-top).
            w.setAlwaysOnTop(wasAot);
        } catch (Exception ignored) {
            // Best-effort only
        }
    }

    @Override
    public void nativeKeyReleased(com.github.kwhat.jnativehook.keyboard.NativeKeyEvent e) {
        // not used
    }

    @Override
    public void nativeKeyTyped(com.github.kwhat.jnativehook.keyboard.NativeKeyEvent e) {
        // not used
    }

    /**
     * While mouse pass-through is active (Selective or Full), forward wheel events to tab scrollers /
     * maps when the pointer is over the overlay. Swing does not receive wheel while
     * {@code WS_EX_TRANSPARENT} is set, so this global hook covers the viewport — not only the
     * scrollbar thumb.
     * <p>
     * Uses {@link MouseInfo#getPointerInfo()} on the EDT for screen coordinates: JNativeHook wheel payloads can lag
     * or disagree with the actual cursor, which breaks zoom-to-cursor on the orbital map.
     */
    @Override
    public void nativeMouseWheelMoved(NativeMouseWheelEvent e) {
        if (!passThroughMode || !OverlayPreferences.isOverlayMousePassThroughToGame()) {
            return;
        }
        if (passThroughFrame == null || !passThroughFrame.isVisible()) {
            return;
        }
        int rot = e.getWheelRotation();
        if (rot == 0) {
            return;
        }
        final int fallbackX = e.getX();
        final int fallbackY = e.getY();
        try {
            SwingUtilities.invokeLater(() -> {
                if (!passThroughMode || !OverlayPreferences.isOverlayMousePassThroughToGame()) {
                    return;
                }
                int sx = fallbackX;
                int sy = fallbackY;
                try {
                    PointerInfo pi = MouseInfo.getPointerInfo();
                    if (pi != null) {
                        Point loc = pi.getLocation();
                        if (loc != null) {
                            sx = loc.x;
                            sy = loc.y;
                        }
                    }
                } catch (HeadlessException | SecurityException ignored) {
                    // keep fallbackX/Y from native event
                }
                EliteOverlayTabbedPane tp = (contentPanel == null) ? null : contentPanel.getTabbedPane();
                if (tp == null) {
                    return;
                }
                Point screen = new Point(sx, sy);
                Rectangle bounds = captureWindowOuterRect(passThroughFrame);
                boolean overMain = bounds != null && bounds.contains(sx, sy);
                if (overMain) {
                    // When WS_EX_TRANSPARENT is cleared over interactive chrome, AWT receives the
                    // wheel — skip native forwarding to avoid double zoom on the ExoBio map.
                    MouseInteractionMode mode = OverlayPreferences.getOverlayMouseInteractionMode();
                    if (mode == MouseInteractionMode.SELECTIVE && tp.isPointerOverSelectiveHit(screen)) {
                        return;
                    }
                    if (mode == MouseInteractionMode.FULL_PASS_THROUGH && tp.isPointerOverBiologyMap(screen)) {
                        return;
                    }
                    if (tp.handlePassThroughMouseWheelAtScreen(sx, sy, rot)) {
                        markNativeInputEventConsumed(e);
                        return;
                    }
                }
                var docking = contentPanel.getTabDockingController();
                if (docking != null && docking.handlePassThroughMouseWheelAtScreen(sx, sy, rot)) {
                    markNativeInputEventConsumed(e);
                }
            });
        } catch (Exception ignored) {
        }
    }

    @Override
    public void nativeMouseMoved(NativeMouseEvent event) {
        org.dce.ed.ui.PassThroughCursorOverlay.dispatchNativeMouseMoved(event.getX(), event.getY());
    }

    @Override
    public void nativeMouseDragged(NativeMouseEvent event) {
        nativeMouseMoved(event);
    }

    /**
     * Best-effort: stop propagating this native event to the OS (Windows/macOS). Unsupported on X11; uses
     * JNativeHook's internal {@code reserved} flag (see upstream {@code doc/ConsumingEvents.md}).
     */
    private static void markNativeInputEventConsumed(NativeInputEvent e) {
        if (e == null) {
            return;
        }
        try {
            java.lang.reflect.Field f = NativeInputEvent.class.getDeclaredField("reserved");
            f.setAccessible(true);
            f.setShort(e, (short) 0x01);
        } catch (Exception ignored) {
        }
    }

    private void prewarmDecoratedDialog() {
    	SwingUtilities.invokeLater(() -> {
    		// Make sure the peer is created.
    		decoratedDialog.addNotify();

    		// Put it somewhere not visible.
    		java.awt.Rectangle b = passThroughFrame.getBounds();
    		decoratedDialog.setBounds(b.x, b.y + 3000, b.width, b.height);

    		// Show once at essentially invisible opacity (decorated window stays opaque for normal use).
    		try {
    			decoratedDialog.setOpacity(0.01f);
    		} catch (Exception ignored) {
    		}

    		decoratedDialog.setVisible(true);

    		// Immediately hide again; restore opacity.
    		decoratedDialog.setVisible(false);
    		try {
    			decoratedDialog.setOpacity(1.0f);
    		} catch (Exception ignored) {
    		}
    	});
    }

}
