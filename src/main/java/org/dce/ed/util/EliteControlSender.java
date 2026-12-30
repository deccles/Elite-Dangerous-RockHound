package org.dce.ed.util;

import java.awt.Rectangle;

import org.dce.ed.binds.EliteControls.Control;
import org.dce.ed.binds.EliteControls.Input;

import com.sun.jna.Native;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef.DWORD;
import com.sun.jna.platform.win32.WinDef.HWND;
import com.sun.jna.platform.win32.WinDef.POINT;
import com.sun.jna.platform.win32.WinDef.WORD;
import com.sun.jna.platform.win32.WinUser.INPUT;
import com.sun.jna.platform.win32.WinUser.KEYBDINPUT;
import com.sun.jna.win32.StdCallLibrary;

/** Works one of Elite's controls with a short press of its key or mouse button. */
public final class EliteControlSender {

    private static final int HOLD_MS = 60;
    /** Down and up flags for mouse buttons 1 to 5; 4 and 5 share theirs. */
    private static final int[][] MOUSE = { {}, { 0x02, 0x04 }, { 0x08, 0x10 }, { 0x20, 0x40 }, { 0x80, 0x100 },
            { 0x80, 0x100 } };

    private interface User32Ext extends StdCallLibrary {
        User32Ext INSTANCE = Native.load("user32", User32Ext.class);

        HWND WindowFromPoint(POINT.ByValue point);
    }

    private EliteControlSender() {
    }

    /** Throws, without pressing anything, when it would not reach the game. */
    public static void tap(Control control) throws InterruptedException {
        tap(control, HOLD_MS);
    }

    private static synchronized void tap(Control control, int holdMs) throws InterruptedException {
        if (!EliteWindowFocus.isEliteForeground()) {
            throw new IllegalStateException("Elite is not the active window");
        }
        if (control.usesMouse() && !pointerOverGame()) {
            throw new IllegalStateException("the mouse pointer is over another window");
        }
        int down = 0;
        try {
            for (Input input : control.inputs()) {
                send(input, true);
                down++;
                Thread.sleep(holdMs);
            }
        } finally {
            while (down-- > 0) { // always let go again
                send(control.inputs().get(down), false);
            }
        }
        Thread.sleep(holdMs);
    }

    /**
     * For a command given on RockHound's own window: brings the game to the front first, and for a mouse button moves
     * the pointer onto the game for the press, since it is still over the button that was clicked.
     */
    public static void tapFromOverlay(Control control) throws InterruptedException {
        tapFromOverlay(control, HOLD_MS);
    }

    /** The same, held for {@code holdMs} and followed by a pause as long. */
    public static synchronized void tapFromOverlay(Control control, int holdMs) throws InterruptedException {
        if (!EliteWindowFocus.isEliteForeground()) {
            EliteWindowFocus.tryBringToForeground();
            Thread.sleep(80);
        }
        POINT was = new POINT();
        if (!control.usesMouse() || pointerOverGame() || !User32.INSTANCE.GetCursorPos(was)) {
            tap(control, holdMs);
            return;
        }
        Rectangle game = EliteWindowFocus.eliteWindowBounds();
        POINT free = game == null ? null : freePoint(game, EliteControlSender::isGameAt);
        if (free == null) {
            throw new IllegalStateException("other windows cover the game");
        }
        try {
            User32.INSTANCE.SetCursorPos(free.x, free.y);
            tap(control, holdMs);
        } finally {
            User32.INSTANCE.SetCursorPos(was.x, was.y);
        }
    }

    interface PointTest {
        boolean test(int x, int y);
    }

    /** A place where the game itself is showing, from the middle outwards; null when it is covered. */
    static POINT freePoint(Rectangle game, PointTest isGame) {
        for (int ring = 0; ring <= 4; ring++) {
            for (int i = -ring; i <= ring; i++) {
                for (int j = -ring; j <= ring; j++) {
                    int x = (int) (game.getCenterX() + i * game.width / 10.0);
                    int y = (int) (game.getCenterY() + j * game.height / 10.0);
                    if (Math.max(Math.abs(i), Math.abs(j)) == ring && isGame.test(x, y)) {
                        return new POINT(x, y);
                    }
                }
            }
        }
        return null;
    }

    private static boolean pointerOverGame() {
        POINT p = new POINT();
        return User32.INSTANCE.GetCursorPos(p) && isGameAt(p.x, p.y);
    }

    /** Overlays that let clicks through do not count as covering the game. */
    private static boolean isGameAt(int x, int y) {
        HWND under = User32Ext.INSTANCE.WindowFromPoint(new POINT.ByValue(x, y));
        HWND game = EliteWindowFocus.findEliteWindow();
        return under != null && game != null && game.equals(User32.INSTANCE.GetAncestor(under, 2)); // GA_ROOT
    }

    private static void send(Input input, boolean down) {
        INPUT[] batch = { event(input, down) };
        if (User32.INSTANCE.SendInput(new DWORD(1), batch, batch[0].size()).intValue() != 1) {
            throw new IllegalStateException("Windows did not accept the key press");
        }
    }

    static INPUT event(Input input, boolean down) {
        INPUT e = (INPUT) new INPUT().toArray(1)[0];
        if (input.mouse() > 0) {
            e.type = new DWORD(INPUT.INPUT_MOUSE);
            e.input.setType("mi");
            e.input.mi.dwFlags = new DWORD(MOUSE[input.mouse()][down ? 0 : 1]);
            e.input.mi.mouseData = new DWORD(input.mouse() > 3 ? input.mouse() - 3 : 0);
        } else {
            e.type = new DWORD(INPUT.INPUT_KEYBOARD);
            e.input.setType("ki");
            e.input.ki.wVk = new WORD(0);
            e.input.ki.wScan = new WORD(input.scan());
            e.input.ki.dwFlags = new DWORD(KEYBDINPUT.KEYEVENTF_SCANCODE
                    | (input.extended() ? KEYBDINPUT.KEYEVENTF_EXTENDEDKEY : 0)
                    | (down ? 0 : KEYBDINPUT.KEYEVENTF_KEYUP));
        }
        return e;
    }
}
