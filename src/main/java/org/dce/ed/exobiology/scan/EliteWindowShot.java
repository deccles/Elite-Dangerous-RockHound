package org.dce.ed.exobiology.scan;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.platform.win32.GDI32;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef.HBITMAP;
import com.sun.jna.platform.win32.WinDef.HDC;
import com.sun.jna.platform.win32.WinDef.HWND;
import com.sun.jna.platform.win32.WinDef.RECT;
import com.sun.jna.platform.win32.WinGDI;
import com.sun.jna.platform.win32.WinNT.HANDLE;
import com.sun.jna.win32.StdCallLibrary;
import com.sun.jna.win32.W32APIOptions;

/**
 * A picture of Elite's own window, without the overlays drawn over it: Windows renders the window for us. Works in
 * borderless and windowed mode, not in exclusive full screen.
 */
final class EliteWindowShot {

    private static final int PW_CLIENTONLY = 1;
    private static final int PW_RENDERFULLCONTENT = 2;

    private interface User32Ext extends StdCallLibrary {
        User32Ext INSTANCE = Native.load("user32", User32Ext.class, W32APIOptions.DEFAULT_OPTIONS);

        boolean PrintWindow(HWND hwnd, HDC hdcBlt, int nFlags);

        boolean IsIconic(HWND hwnd);
    }

    private EliteWindowShot() {
    }

    static BufferedImage take(HWND window) {
        RECT r = new RECT();
        if (User32Ext.INSTANCE.IsIconic(window) || !User32.INSTANCE.GetClientRect(window, r) || r.right <= 0
                || r.bottom <= 0) {
            throw new IllegalStateException("Elite is minimised");
        }
        BufferedImage image = print(window, r.right, r.bottom);
        if (image == null || blank(image)) {
            throw new IllegalStateException("Elite's picture came out black; use borderless mode");
        }
        return image;
    }

    private static BufferedImage print(HWND window, int width, int height) {
        HDC screen = User32.INSTANCE.GetDC(null);
        HDC memory = GDI32.INSTANCE.CreateCompatibleDC(screen);
        HBITMAP bitmap = GDI32.INSTANCE.CreateCompatibleBitmap(screen, width, height);
        HANDLE old = GDI32.INSTANCE.SelectObject(memory, bitmap);
        try {
            boolean ok = User32Ext.INSTANCE.PrintWindow(window, memory, PW_CLIENTONLY | PW_RENDERFULLCONTENT);
            GDI32.INSTANCE.SelectObject(memory, old); // GetDIBits needs the bitmap deselected
            if (!ok) {
                return null;
            }
            WinGDI.BITMAPINFO info = new WinGDI.BITMAPINFO();
            info.bmiHeader.biWidth = width;
            info.bmiHeader.biHeight = -height; // top row first
            info.bmiHeader.biPlanes = 1;
            info.bmiHeader.biBitCount = 32;
            info.bmiHeader.biCompression = WinGDI.BI_RGB;
            Memory buffer = new Memory(4L * width * height);
            if (GDI32.INSTANCE.GetDIBits(memory, bitmap, 0, height, buffer, info, WinGDI.DIB_RGB_COLORS) != height) {
                return null;
            }
            BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            int[] pixels = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
            buffer.read(0, pixels, 0, pixels.length);
            for (int i = 0; i < pixels.length; i++) {
                pixels[i] &= 0xFFFFFF;
            }
            return image;
        } finally {
            GDI32.INSTANCE.DeleteObject(bitmap);
            GDI32.INSTANCE.DeleteDC(memory);
            User32.INSTANCE.ReleaseDC(null, screen);
        }
    }

    private static boolean blank(BufferedImage image) {
        int stepX = Math.max(1, image.getWidth() / 64);
        int stepY = Math.max(1, image.getHeight() / 36);
        for (int y = stepY / 2; y < image.getHeight(); y += stepY) {
            for (int x = stepX / 2; x < image.getWidth(); x += stepX) {
                int c = image.getRGB(x, y);
                if (Math.max((c >> 16) & 255, Math.max((c >> 8) & 255, c & 255)) > 16) {
                    return false;
                }
            }
        }
        return true;
    }
}
