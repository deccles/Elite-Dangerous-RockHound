package org.dce.ed;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Rectangle;
import java.awt.Window;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;

import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JMenuBar;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import org.dce.ed.util.AppIconUtil;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.WinDef.HWND;
import org.dce.ed.ui.EdoUi;
import org.dce.ed.ui.OverlayBackgroundPanel;

/**
 * Decorated window (min/max/resize) where ONLY the background fades.
 *
 * Implementation detail:
 * - Do NOT use setOpacity() (that fades everything)
 * - Instead paint the content background with an alpha channel
 */
public class DecoratedOverlayDialog extends JFrame implements OverlayUiPreviewHost {

	private static final long serialVersionUID = 1L;


	private final OverlayContentPanel contentPanel;
	private final String clientKey;

	private Runnable onRequestSwitchToPassThrough;

	private JMenuBar menuBar;
	private JLabel statusLabel;
	private JPanel fleetCarrierTimeBadgeHost;
	private JLabel fleetCarrierTimeLabel;
	private JPanel fleetCarrierAnnouncementHost;
	private JLabel fleetCarrierAnnouncementLabel;
	private volatile CargoMonitor.Snapshot lastCargoSnapshot;
	private String lastRightStatusText = "";
	private JComponent transitionShield;

	/** Same full-area fill as {@link OverlayFrame} so theme/overlay color shows in non-pass-through mode. */
	private OverlayBackgroundPanel decoratedBackgroundPanel;

	/**
	 * Used on exit to flush session state the same way the pass-through frame does; optional for tests / alternate
	 * construction paths.
	 */
	private OverlayFrame persistenceDelegate;

	/**
	 * Minimal DWM binding.
	 */
	private interface DwmApi extends Library {
		DwmApi INSTANCE = Native.load("dwmapi", DwmApi.class);

		int DwmSetWindowAttribute(HWND hwnd, int dwAttribute, Pointer pvAttribute, int cbAttribute);
	}

	public DecoratedOverlayDialog(Window owner, OverlayContentPanel contentPanel, String clientKey) {
	    this(contentPanel, clientKey);
	    // Don't call setLocationRelativeTo(owner).
	    // The toggle logic will always setBounds() before showing, and calling
	    // setLocationRelativeTo causes a visible "first show" jump.
	}


	public DecoratedOverlayDialog(OverlayContentPanel contentPanel, String clientKey) {
		super("RockHound");

		this.contentPanel = contentPanel;
		this.clientKey = clientKey;

		seedInitialThemeChrome();

		setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
		setLayout(new BorderLayout());
		// Match OverlayFrame so mode switches do not fight different minimum sizes.
		setMinimumSize(new Dimension(260, 200));

		this.menuBar = createMenuBar();
		setJMenuBar(menuBar);

		AppIconUtil.applyAppIcon(this, AppIconUtil.APP_ICON_RESOURCE);

		// Save position shortly after a move/resize, not only on a clean exit.
		javax.swing.Timer boundsPersistTimer = new javax.swing.Timer(750, e -> {
			if (isShowing() && !OverlayFrame.isWindowMaximizedOrFullScreen(this)) {
				OverlayFrame.persistOuterBounds(this);
			}
		});
		boundsPersistTimer.setRepeats(false);
		addComponentListener(new java.awt.event.ComponentAdapter() {
			@Override
			public void componentMoved(java.awt.event.ComponentEvent e) {
				if (isShowing()) {
					boundsPersistTimer.restart();
				}
			}

			@Override
			public void componentResized(java.awt.event.ComponentEvent e) {
				if (isShowing()) {
					boundsPersistTimer.restart();
				}
			}
		});

		addWindowListener(new WindowAdapter() {

		    @Override
		    public void windowOpened(WindowEvent e) {
		        applyDarkTitleBarIfSupported();
		    }

		    @Override
		    public void windowActivated(WindowEvent e) {
		        applyDarkTitleBarIfSupported();
		    }

		    @Override
		    public void windowClosing(WindowEvent e) {
		        if (persistenceDelegate != null) {
		            persistenceDelegate.flushSessionStateNow();
		        }
		        OverlayFrame.persistOuterBounds(DecoratedOverlayDialog.this);
		        dispose();
		        System.exit(0);
		    }
		});

	}

	public void setOnRequestSwitchToPassThrough(Runnable onRequestSwitchToPassThrough) {
		this.onRequestSwitchToPassThrough = onRequestSwitchToPassThrough;
	}

	public void setPersistenceDelegate(OverlayFrame overlayFrame) {
		this.persistenceDelegate = overlayFrame;
	}

	/** Exec triggers live on the pass-through frame even when the decorated window is visible. */
	public org.dce.ed.exec.ExecTriggerService getExecTriggerService() {
		return persistenceDelegate != null ? persistenceDelegate.getExecTriggerService() : null;
	}

	/** Persist window bounds and session before {@link org.dce.ed.util.OverlayAppRestart}. */
	public void prepareForApplicationRestart() {
		if (persistenceDelegate != null) {
			persistenceDelegate.flushSessionStateNow();
		}
		OverlayFrame.persistOuterBounds(this);
	}

	private void firePassThroughRequest() {
		Runnable r = onRequestSwitchToPassThrough;
		if (r != null) {
			r.run();
		}
	}

	public void attachContent() {
		if (contentPanel.getParent() != null) {
			contentPanel.getParent().remove(contentPanel);
		}

		ensureDecoratedBackgroundPanel();
		decoratedBackgroundPanel.removeAll();
		decoratedBackgroundPanel.add(contentPanel, BorderLayout.CENTER);
		setContentPane(decoratedBackgroundPanel);

		revalidate();
		repaint();

		applyOverlayBackgroundFromPreferences(false);
		applyUiFontPreferences();
		setAlwaysOnTop(OverlayPreferences.isNonOverlayAlwaysOnTop()
				&& org.dce.ed.util.EliteWindowFocus.isEliteForeground());

		installStatusArea();

	}

	/** Theme-colored shell before first show so the OS client area is not default white. */
	private void seedInitialThemeChrome() {
		Color base = EdoUi.User.BACKGROUND != null ? EdoUi.User.BACKGROUND : Color.BLACK;
		setBackground(base);
		if (getRootPane() != null) {
			getRootPane().setBackground(base);
		}
		ensureDecoratedBackgroundPanel();
		decoratedBackgroundPanel.setPaintColor(new Color(base.getRed(), base.getGreen(), base.getBlue(), 255));
	}

	private void ensureDecoratedBackgroundPanel() {
		if (decoratedBackgroundPanel != null) {
			return;
		}
		decoratedBackgroundPanel = new OverlayBackgroundPanel();
		decoratedBackgroundPanel.setOpaque(false);
		decoratedBackgroundPanel.setLayout(new BorderLayout());
		setContentPane(decoratedBackgroundPanel);
	}

	private void installStatusArea() {
		EliteOverlayTabbedPane tp = (contentPanel == null) ? null : contentPanel.getTabbedPane();
		if (tp != null) {
			tp.addDockedStateListener(docked -> updateStatusLabel());
			tp.addLoadoutChangeListener(this::updateStatusLabel);
		}

		NpcCrewTracker.getInstance().addListener(this::updateStatusLabel);

		CargoMonitor.getInstance().addListener(snap -> {
			lastCargoSnapshot = snap;
			updateStatusLabel();
		});

		// Initial paint.
		lastCargoSnapshot = CargoMonitor.getInstance().getSnapshot();
		updateStatusLabel();
	}

	/**
	 * Show a temporary dark shield while switching windows to mask compositor flashes.
	 */
	public void showTransitionShield() {
		if (transitionShield == null) {
			transitionShield = new javax.swing.JPanel();
			transitionShield.setOpaque(true);
			transitionShield.setBackground(EdoUi.User.BACKGROUND != null ? EdoUi.User.BACKGROUND : Color.BLACK);
		}
		javax.swing.JLayeredPane lp = getLayeredPane();
		if (lp == null) {
			return;
		}
		int w = Math.max(getWidth(), 1);
		int h = Math.max(getHeight(), 1);
		transitionShield.setBounds(0, 0, w, h);
		if (transitionShield.getParent() != lp) {
			lp.add(transitionShield, javax.swing.JLayeredPane.DRAG_LAYER);
		}
		transitionShield.setVisible(true);
		lp.revalidate();
		lp.repaint();
	}

	public void hideTransitionShield() {
		if (transitionShield == null) {
			return;
		}
		if (transitionShield.getParent() != null) {
			transitionShield.getParent().remove(transitionShield);
		}
		transitionShield.setVisible(false);
		repaint();
	}

	/**
	 * Decorated startup: realize and paint off-screen, then move on-screen so Windows does not flash a
	 * white client area while Swing applies the theme.
	 */
	public void showThemedWhenReady(Runnable afterVisible) {
		prepareForShow();
		showTransitionShield();

		Rectangle target = getBounds();
		int w = Math.max(getMinimumSize().width, target.width > 0 ? target.width : 400);
		int h = Math.max(getMinimumSize().height, target.height > 0 ? target.height : 800);

		// Peer creation + first paint happen off the visible desktop.
		setBounds(target.x, target.y + 5000, w, h);

		boolean opacitySupported = true;
		try {
			setOpacity(0.01f);
		} catch (Exception ignored) {
			opacitySupported = false;
		}

		setVisible(true);
		validate();
		repaint();
		applyDarkTitleBarIfSupported();

		setBounds(target.x, target.y, w, h);
		toFront();

		if (opacitySupported) {
			try {
				setOpacity(1.0f);
			} catch (Exception ignored) {
			}
		}

		SwingUtilities.invokeLater(() -> {
			validate();
			repaint();
			hideTransitionShield();
			if (afterVisible != null) {
				afterVisible.run();
			}
		});
	}

	/**
	 * Prepare decorated window visuals before first show to avoid bright default paints.
	 */
	public void prepareForShow() {
		try {
			Color base = EdoUi.User.BACKGROUND != null ? EdoUi.User.BACKGROUND : Color.BLACK;
			getContentPane().setBackground(base);
			getRootPane().setBackground(base);
			applyOverlayBackgroundFromPreferences(false);
			applyUiFontPreferences();
			validate();
			repaint();
		} catch (Exception ignored) {
		}
	}

	/** Called by OverlayFrame when this dialog is the visible status display (single entry point). */
	public void setRightStatusText(String text) {
		this.lastRightStatusText = text != null ? text : "";
		updateStatusLabel();
	}

	private void updateStatusLabel() {
		if (statusLabel == null) {
			return;
		}

		Runnable r = () -> {
			boolean limpet = shouldShowLowLimpetWarning();
			boolean fighterPilot = shouldShowNoFighterPilotWarning();
			OverlayFrame frame = OverlayFrame.overlayFrame;
			boolean showExec = frame != null && frame.hasExecOverlayStatus();
			boolean marqueeData = frame != null && !frame.isMarqueeRightStatusEmpty();
			boolean trailingSep = marqueeData || limpet || fighterPilot || showExec;
			OverlayFrame.updateFleetCarrierTimeBadgeExternal(fleetCarrierTimeBadgeHost, fleetCarrierTimeLabel);
			// A failure gets the whole line, as in the pass-through window.
			boolean execErr = showExec && frame.isExecOverlayStatusError();
			if (execErr) {
				OverlayMenuStatusBar.applyFleetAnnouncementCollapsedLayout(
						fleetCarrierAnnouncementHost, fleetCarrierAnnouncementLabel);
			} else {
				OverlayFrame.updateFleetCarrierAnnouncementExternal(
						fleetCarrierAnnouncementHost, fleetCarrierAnnouncementLabel, trailingSep);
			}
			String right = lastRightStatusText != null ? lastRightStatusText.trim() : "";
			String full = OverlayFrame.buildDecoratedMenuStatusHtml(right, limpet, fighterPilot);
			String execFrag = frame != null ? frame.buildExecOverlayStatusHtmlFragment() : "";
			if (!execFrag.isEmpty()) {
				full = OverlayFrame.mergeExecIntoDecoratedStatus(execFrag, execErr ? "" : full);
			}
			if (full.isEmpty() || OverlayFrame.isRightStatusHtmlVisuallyEmpty(full)) {
				statusLabel.setText("");
				statusLabel.setVisible(false);
				return;
			}
			statusLabel.setText(full);
			if (execErr) {
				statusLabel.setForeground(EdoUi.User.ERROR);
				statusLabel.setCursor(Cursor.getDefaultCursor());
			} else if (limpet || fighterPilot) {
				statusLabel.setForeground(EdoUi.User.ERROR);
				statusLabel.setCursor(Cursor.getDefaultCursor());
			} else if (full.contains("New version")) {
				statusLabel.setForeground(EdoUi.User.SUCCESS);
				statusLabel.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
			} else {
				statusLabel.setForeground(EdoUi.Internal.MENU_FG_LIGHT);
				statusLabel.setCursor(Cursor.getDefaultCursor());
			}
			statusLabel.setVisible(true);
		};

		if (SwingUtilities.isEventDispatchThread()) {
			r.run();
		} else {
			SwingUtilities.invokeLater(r);
		}
	}

	private boolean shouldShowLowLimpetWarning() {
		EliteOverlayTabbedPane tp = (contentPanel == null) ? null : contentPanel.getTabbedPane();
		boolean docked = tp != null && tp.isCurrentlyDocked();
		return EliteOverlayTabbedPane.shouldShowLowLimpetWarning(
				docked,
				lastCargoSnapshot
		);
	}

	private boolean shouldShowNoFighterPilotWarning() {
		EliteOverlayTabbedPane tp = (contentPanel == null) ? null : contentPanel.getTabbedPane();
		boolean docked = tp != null && tp.isCurrentlyDocked();
		return EliteOverlayTabbedPane.shouldShowNoFighterPilotWarning(docked);
	}

	private JMenuBar createMenuBar() {
		OverlayMenuStatusBar.Result r = OverlayMenuStatusBar.build(this, clientKey, true, this::firePassThroughRequest);
		statusLabel = r.statusLabel;
		fleetCarrierTimeBadgeHost = r.fleetCarrierTimeBadgeHost;
		fleetCarrierTimeLabel = r.fleetCarrierTimeLabel;
		fleetCarrierAnnouncementHost = r.fleetCarrierAnnouncementHost;
		fleetCarrierAnnouncementLabel = r.fleetCarrierAnnouncementLabel;
		return r.menuBar;
	}

	private void applyDarkTitleBarIfSupported() {
		String os = System.getProperty("os.name");
		if (os == null || !os.toLowerCase().contains("windows")) {
			return;
		}

		if (!isDisplayable()) {
			SwingUtilities.invokeLater(this::applyDarkTitleBarIfSupported);
			return;
		}

		try {
			Pointer ptr = Native.getComponentPointer(this);
			if (ptr == null) {
				return;
			}

			HWND hwnd = new HWND(ptr);

			Memory mem = new Memory(4);
			mem.setInt(0, 1);

			DwmApi.INSTANCE.DwmSetWindowAttribute(hwnd, 20, mem, 4);
			DwmApi.INSTANCE.DwmSetWindowAttribute(hwnd, 19, mem, 4);

		} catch (Throwable ignored) {
		}
	}

	@Override
	public boolean isPassThroughEnabled() {
		return false;
	}

	@Override
	public void applyUiFontPreferences() {
		OverlayPreferences.clearUiFontLivePreview();
		contentPanel.applyUiFontPreferences();
		if (statusLabel != null && fleetCarrierTimeLabel != null) {
			Font rowFont = OverlayMenuStatusBar.statusRowFontFromPreferences();
			statusLabel.setFont(rowFont);
			fleetCarrierTimeLabel.setFont(rowFont);
			if (fleetCarrierAnnouncementLabel != null) {
				fleetCarrierAnnouncementLabel.setFont(rowFont);
			}
			OverlayMenuStatusBar.clearFleetBadgeSlotCache(fleetCarrierTimeBadgeHost);
			OverlayFrame.updateFleetCarrierTimeBadgeExternal(fleetCarrierTimeBadgeHost, fleetCarrierTimeLabel);
			OverlayFrame.updateFleetCarrierAnnouncementExternal(
					fleetCarrierAnnouncementHost, fleetCarrierAnnouncementLabel);
		}
		revalidate();
		repaint();
	}


    @Override
    public void applyThemeFromPreferences() {
        OverlayPreferences.applyThemeToEdoUi();

        if (contentPanel != null) {
            contentPanel.rebuildTabbedPane();
        }
        if (persistenceDelegate != null) {
            persistenceDelegate.onTabbedPaneRebuilt();
        }

        refreshMenuBarAccentColors();
        repaint();
    }

    @Override
    public void refreshSystemTabFromSavedPreferences() {
        EliteOverlayTabbedPane tabs = (contentPanel != null) ? contentPanel.getTabbedPane() : null;
        if (tabs != null) {
            tabs.getSystemTabPanel().refreshFromSavedOverlayPreferences();
        }
    }

    @Override
    public void refreshOverlayTabBarFromSavedPreferences() {
        EliteOverlayTabbedPane tabs = (contentPanel != null) ? contentPanel.getTabbedPane() : null;
        if (tabs != null) {
            tabs.refreshOverlayTabBarFromSavedPreferences();
        }
    }

	/**
	 * Swing stores foreground {@link Color} instances; after {@link OverlayPreferences#applyThemeToEdoUi()}
	 * the accent must be pushed again into the menu bar.
	 */
	private void refreshMenuBarAccentColors() {
		OverlayMenuStatusBar.refreshMenuBarTheme(menuBar);
		OverlayFrame.updateFleetCarrierTimeBadgeExternal(fleetCarrierTimeBadgeHost, fleetCarrierTimeLabel);
		OverlayFrame.updateFleetCarrierAnnouncementExternal(
				fleetCarrierAnnouncementHost, fleetCarrierAnnouncementLabel);
	}

	@Override
	public void applyUiFontPreview(Font font) {
		if (font == null) {
			return;
		}
		OverlayPreferences.setUiFontLivePreview(font);
		contentPanel.applyUiFont(font);
		if (statusLabel != null && fleetCarrierTimeLabel != null) {
			Font rowFont = OverlayMenuStatusBar.statusRowFontFromPreferences();
			statusLabel.setFont(rowFont);
			fleetCarrierTimeLabel.setFont(rowFont);
			if (fleetCarrierAnnouncementLabel != null) {
				fleetCarrierAnnouncementLabel.setFont(rowFont);
			}
			OverlayMenuStatusBar.clearFleetBadgeSlotCache(fleetCarrierTimeBadgeHost);
			OverlayFrame.updateFleetCarrierTimeBadgeExternal(fleetCarrierTimeBadgeHost, fleetCarrierTimeLabel);
			OverlayFrame.updateFleetCarrierAnnouncementExternal(
					fleetCarrierAnnouncementHost, fleetCarrierAnnouncementLabel);
		}
		revalidate();
		repaint();
	}

	@Override
	public void revertUiFontLivePreview(Font savedFont) {
		OverlayPreferences.clearUiFontLivePreview();
		if (savedFont != null) {
			contentPanel.applyUiFont(savedFont);
		}
		if (savedFont != null && statusLabel != null && fleetCarrierTimeLabel != null) {
			Font rowFont = OverlayMenuStatusBar.statusRowFontFromPreferences();
			statusLabel.setFont(rowFont);
			fleetCarrierTimeLabel.setFont(rowFont);
			if (fleetCarrierAnnouncementLabel != null) {
				fleetCarrierAnnouncementLabel.setFont(rowFont);
			}
			OverlayMenuStatusBar.clearFleetBadgeSlotCache(fleetCarrierTimeBadgeHost);
			OverlayFrame.updateFleetCarrierTimeBadgeExternal(fleetCarrierTimeBadgeHost, fleetCarrierTimeLabel);
			OverlayFrame.updateFleetCarrierAnnouncementExternal(
					fleetCarrierAnnouncementHost, fleetCarrierAnnouncementLabel);
		}
		revalidate();
		repaint();
	}

	@Override
	public void applyOverlayBackgroundFromPreferences(boolean passThroughMode) {
		int rgb = OverlayPreferences.getUiBackgroundRgb();
		int pct = OverlayPreferences.getNormalTransparencyPercent();
		applyOverlayBackgroundPreview(false, rgb, pct);
	}

	@Override
	public void applyOverlayBackgroundPreview(boolean passThroughMode, int rgb, int transparencyPercent) {

		// Do NOT call setOpacity() here. That fades ALL text and UI.
		// Instead: make the background color translucent.
		int pct = Math.max(0, Math.min(100, transparencyPercent));

		// Your existing preference semantics were "transparency percent".
		// 0% transparency => alpha 255 (opaque)
		// 100% transparency => alpha 0 (fully transparent background)
		int alpha = (int) Math.round(255.0 * (1.0 - (pct / 100.0)));

		if (alpha < 0) {
			alpha = 0;
		}
		if (alpha > 255) {
			alpha = 255;
		}

		Color base = EdoUi.rgb((rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF);
		Color bg = EdoUi.withAlpha(base, alpha);

		// Match pass-through window: paint fill behind non-opaque children (see OverlayFrame).
		if (decoratedBackgroundPanel != null) {
			if (alpha <= 0) {
				// This window is a normal decorated JFrame, not a per-pixel layered overlay. When overlay
				// prefs say "100% transparent", painting alpha-0 would skip the plate and leave random
				// framebuffer (often neon green) in gaps. Keep theme RGB as an opaque backing plate.
				decoratedBackgroundPanel.setPaintColor(new Color(base.getRed(), base.getGreen(), base.getBlue(), 255));
			} else {
				decoratedBackgroundPanel.setPaintColor(bg);
			}
		}

		// Same semantics as OverlayFrame.applyOverlayBackgroundPreview (pct > 0 => non-opaque Swing fill off).
		boolean treatAsTransparent = pct > 0;
		contentPanel.applyOverlayBackground(bg, treatAsTransparent);

		// Match content pane to theme so transparent / non-opaque regions don't read as flat black.
		getContentPane().setBackground(base);

		if (menuBar != null) {
			refreshMenuBarAccentColors();
		}

		revalidate();
		repaint();
	}
}