package org.dce.ed.exobiology.scan;

import java.awt.image.BufferedImage;

import com.sun.jna.Function;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.Guid.GUID;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.win32.StdCallLibrary;

/**
 * Windows' built-in text recognition ({@code Windows.Media.Ocr}), called through its COM interfaces: Java has no
 * binding for it. The numbers passed to {@link #call} are places in each interface's method table, where 0 to 5 are
 * the same for all. Every method must be called from the thread that opened the reader.
 */
final class WindowsTextReader implements AutoCloseable {

    private interface WinRt extends StdCallLibrary {
        WinRt INSTANCE = Native.load("combase", WinRt.class);

        int RoInitialize(int type);

        void RoUninitialize();

        int WindowsCreateString(char[] text, int length, PointerByReference out);

        int WindowsDeleteString(Pointer string);

        Pointer WindowsGetStringRawBuffer(Pointer string, IntByReference length);

        int RoGetActivationFactory(Pointer name, GUID.ByReference iid, PointerByReference out);

        int RoActivateInstance(Pointer name, PointerByReference out);
    }

    private static final String OCR_STATICS = "{5BFFA85A-3384-3540-9940-699120D428A8}";
    private static final String BITMAP_STATICS = "{DF0385DB-672F-4A9D-806E-C2442F343E86}";
    private static final String DATA_WRITER = "{64B89265-D341-4922-B38A-DD4AF8808C4E}";
    private static final String ASYNC_INFO = "{00000036-0000-0000-C000-000000000046}";
    private static final int BGRA8 = 87;
    private static final int MULTITHREADED = 1;
    private static final int RPC_E_CHANGED_MODE = 0x80010106;
    private static final long TIMEOUT_NANOS = 5_000_000_000L;

    private final boolean initialized;
    private Pointer engine;
    private Pointer bitmaps;

    WindowsTextReader() {
        int hr = WinRt.INSTANCE.RoInitialize(MULTITHREADED);
        if (hr < 0 && hr != RPC_E_CHANGED_MODE) {
            check(hr);
        }
        initialized = hr >= 0;
        try {
            Pointer statics = factory("Windows.Media.Ocr.OcrEngine", OCR_STATICS);
            try {
                engine = get(statics, 10); // TryCreateFromUserProfileLanguages
            } finally {
                release(statics);
            }
            if (engine == null) {
                throw new IllegalStateException("Windows has no text recognition installed for your language");
            }
            bitmaps = factory("Windows.Graphics.Imaging.SoftwareBitmap", BITMAP_STATICS);
        } catch (RuntimeException e) {
            close();
            throw e;
        }
    }

    /** The text in a picture, lines joined by spaces. */
    String read(BufferedImage image) {
        int w = image.getWidth();
        int h = image.getHeight();
        Memory pixels = new Memory(4L * w * h);
        int[] rgb = image.getRGB(0, 0, w, h, null, 0, w);
        for (int i = 0; i < rgb.length; i++) {
            rgb[i] |= 0xFF000000;
        }
        pixels.write(0, rgb, 0, rgb.length);
        Pointer writer = null;
        Pointer buffer = null;
        Pointer bitmap = null;
        Pointer running = null;
        Pointer result = null;
        try {
            Pointer made = activate("Windows.Storage.Streams.DataWriter");
            try {
                writer = query(made, DATA_WRITER);
            } finally {
                release(made);
            }
            call(writer, 12, (int) pixels.size(), pixels); // WriteBytes
            buffer = get(writer, 31); // DetachBuffer
            PointerByReference out = new PointerByReference();
            call(bitmaps, 9, buffer, BGRA8, w, h, out); // CreateCopyFromBuffer
            bitmap = out.getValue();
            call(engine, 6, bitmap, out); // RecognizeAsync
            running = out.getValue();
            await(running);
            result = get(running, 8); // GetResults
            Pointer text = get(result, 8); // Text
            try {
                IntByReference length = new IntByReference();
                Pointer raw = WinRt.INSTANCE.WindowsGetStringRawBuffer(text, length);
                return raw == null || length.getValue() == 0 ? "" : new String(raw.getCharArray(0, length.getValue()));
            } finally {
                WinRt.INSTANCE.WindowsDeleteString(text);
            }
        } finally {
            release(result);
            release(running);
            release(bitmap);
            release(buffer);
            release(writer);
        }
    }

    private static void await(Pointer running) {
        Pointer info = query(running, ASYNC_INFO);
        try {
            long until = System.nanoTime() + TIMEOUT_NANOS;
            IntByReference status = new IntByReference();
            while (true) {
                call(info, 7, status); // Status: 0 started, 1 completed
                if (status.getValue() == 1) {
                    return;
                }
                if (status.getValue() != 0 || System.nanoTime() > until) {
                    throw new IllegalStateException("Windows could not read the text");
                }
                try {
                    Thread.sleep(3);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Stopped", e);
                }
            }
        } finally {
            release(info);
        }
    }

    @Override
    public void close() {
        release(engine);
        release(bitmaps);
        engine = null;
        bitmaps = null;
        if (initialized) {
            WinRt.INSTANCE.RoUninitialize();
        }
    }

    private static Pointer factory(String name, String iid) {
        Pointer s = string(name);
        try {
            PointerByReference out = new PointerByReference();
            check(WinRt.INSTANCE.RoGetActivationFactory(s, new GUID.ByReference(new GUID(iid)), out));
            return out.getValue();
        } finally {
            WinRt.INSTANCE.WindowsDeleteString(s);
        }
    }

    private static Pointer activate(String name) {
        Pointer s = string(name);
        try {
            PointerByReference out = new PointerByReference();
            check(WinRt.INSTANCE.RoActivateInstance(s, out));
            return out.getValue();
        } finally {
            WinRt.INSTANCE.WindowsDeleteString(s);
        }
    }

    private static Pointer string(String text) {
        PointerByReference out = new PointerByReference();
        check(WinRt.INSTANCE.WindowsCreateString(text.toCharArray(), text.length(), out));
        return out.getValue();
    }

    private static Pointer query(Pointer object, String iid) {
        PointerByReference out = new PointerByReference();
        call(object, 0, new GUID.ByReference(new GUID(iid)), out);
        return out.getValue();
    }

    private static Pointer get(Pointer object, int method) {
        PointerByReference out = new PointerByReference();
        call(object, method, out);
        return out.getValue();
    }

    private static void call(Pointer object, int method, Object... args) {
        Object[] all = new Object[args.length + 1];
        all[0] = object;
        System.arraycopy(args, 0, all, 1, args.length);
        check(method(object, method).invokeInt(all));
    }

    private static Function method(Pointer object, int method) {
        return Function.getFunction(object.getPointer(0).getPointer((long) method * Native.POINTER_SIZE),
                Function.ALT_CONVENTION);
    }

    private static void release(Pointer object) {
        if (object != null) {
            method(object, 2).invokeInt(new Object[] { object });
        }
    }

    private static void check(int hr) {
        if (hr < 0) {
            throw new IllegalStateException(String.format("Windows text recognition failed (0x%08X)", hr));
        }
    }
}
