package org.dce.ed.ui;

import java.awt.AWTEvent;
import java.awt.Component;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;

import javax.swing.JComboBox;
import javax.swing.SwingUtilities;
import javax.swing.text.JTextComponent;

/**
 * Keeps overlay windows from taking focus away from the game while they are in a pass-through mouse mode.
 * <p>
 * A non-focusable AWT window is created with {@code WS_EX_NOACTIVATE}, so a click that lands on it
 * (Selective controls, chrome, or any visible pixel when {@code WS_EX_TRANSPARENT} is not stamped)
 * still reaches Swing but does not activate the window, and Elite keeps keyboard/mouse focus.
 * <p>
 * Exception: clicking an editable text field (or editable combo box) unlocks the window so the user can
 * type. It is locked again as soon as it loses focus.
 */
public final class OverlayNoActivateSupport {

    private static final Map<Window, BooleanSupplier> WINDOWS = new WeakHashMap<>();
    private static boolean listenerInstalled;

    private OverlayNoActivateSupport() {
    }

    /**
     * Registers {@code window}. {@code noActivateWanted} is consulted on focus changes and text-field clicks;
     * call {@link #apply} whenever its answer changes (mouse-mode switches).
     */
    public static void install(Window window, BooleanSupplier noActivateWanted) {
        if (window == null || noActivateWanted == null) {
            return;
        }
        synchronized (WINDOWS) {
            WINDOWS.put(window, noActivateWanted);
            if (!listenerInstalled) {
                Toolkit.getDefaultToolkit().addAWTEventListener(
                        OverlayNoActivateSupport::onMouseEvent, AWTEvent.MOUSE_EVENT_MASK);
                listenerInstalled = true;
            }
        }
        window.addWindowListener(new WindowAdapter() {
            @Override
            public void windowDeactivated(WindowEvent e) {
                relockIfWanted(window);
            }
        });
        window.addWindowFocusListener(new WindowAdapter() {
            @Override
            public void windowLostFocus(WindowEvent e) {
                relockIfWanted(window);
            }
        });
        apply(window, noActivateWanted.getAsBoolean());
    }

    /** {@code true}: the window never activates (clicks still work). {@code false}: ordinary window. */
    public static void apply(Window window, boolean noActivate) {
        if (window == null) {
            return;
        }
        boolean focusable = !noActivate;
        if (window.getFocusableWindowState() != focusable) {
            window.setFocusableWindowState(focusable);
        }
        window.setAutoRequestFocus(focusable);
    }

    /** True for components that need keyboard focus to be usable (typing). */
    public static boolean needsKeyboardFocus(Component c) {
        for (Component cur = c; cur != null && !(cur instanceof Window); cur = cur.getParent()) {
            if (cur instanceof JTextComponent text) {
                return text.isEditable() && text.isEnabled();
            }
            if (cur instanceof JComboBox<?> combo) {
                return combo.isEditable() && combo.isEnabled();
            }
        }
        return false;
    }

    private static void relockIfWanted(Window window) {
        BooleanSupplier wanted;
        synchronized (WINDOWS) {
            wanted = WINDOWS.get(window);
        }
        if (wanted != null && wanted.getAsBoolean()) {
            apply(window, true);
        }
    }

    private static void onMouseEvent(AWTEvent event) {
        if (event.getID() != MouseEvent.MOUSE_PRESSED || !(event instanceof MouseEvent me)) {
            return;
        }
        if (!(me.getSource() instanceof Component src)) {
            return;
        }
        Window window = src instanceof Window w ? w : SwingUtilities.getWindowAncestor(src);
        if (window == null || window.getFocusableWindowState()) {
            return;
        }
        BooleanSupplier wanted;
        synchronized (WINDOWS) {
            wanted = WINDOWS.get(window);
        }
        if (wanted == null || !wanted.getAsBoolean()) {
            return;
        }
        Component target = SwingUtilities.getDeepestComponentAt(src, me.getX(), me.getY());
        if (target == null) {
            target = src;
        }
        if (!needsKeyboardFocus(target)) {
            return;
        }
        // The user clicked a text field: let this window take focus so they can type.
        apply(window, false);
        Component focusTarget = target;
        SwingUtilities.invokeLater(() -> {
            window.toFront();
            focusTarget.requestFocusInWindow();
        });
    }
}
