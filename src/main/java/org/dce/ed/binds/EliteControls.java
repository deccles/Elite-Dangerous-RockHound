package org.dce.ed.binds;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import org.dce.ed.EdoTestFlags;
import org.dce.ed.OverlayPreferences;
import org.dce.ed.util.EliteWindowFocus;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef.HWND;
import com.sun.jna.win32.StdCallLibrary;

/**
 * How to work one of Elite's controls from the computer, whatever the commander bound it to: a keyboard key or a
 * mouse button, from either slot, with or without modifiers. A control that is only on a controller or joystick has
 * none, because Windows gives programs no way to press those.
 *
 * <p>Keys are held as scan codes, which is what Elite listens to. It names letters and signs by the commander's
 * keyboard layout, so those are looked up in the layout of the game's window.
 */
public final class EliteControls {

    /** One key or mouse button. {@code mouse} is 1 to 5, or 0 for a key. */
    public record Input(int scan, boolean extended, int mouse) {
    }

    /** The inputs in the order they go down (modifiers first), and a name such as {@code Ctrl+E} or {@code Mouse 1}. */
    public record Control(List<Input> inputs, String label) {

        public boolean usesMouse() {
            return inputs.stream().anyMatch(i -> i.mouse() > 0);
        }
    }

    /** The scan code of the key that types a character, or 0. */
    interface Layout {
        int scan(char c);
    }

    private interface User32Ext extends StdCallLibrary {
        User32Ext INSTANCE = Native.load("user32", User32Ext.class);

        Pointer GetKeyboardLayout(int thread);

        short VkKeyScanExW(char c, Pointer layout);

        int MapVirtualKeyExW(int code, int type, Pointer layout);
    }

    private static final int EXTENDED = 0x100;
    /** Keys that are in the same place on every keyboard, and the US places of the signs. */
    private static final Map<String, Integer> SCANS = new HashMap<>();
    private static final Map<String, Character> SIGNS = new HashMap<>();

    static {
        rows(0x02, "1", "2", "3", "4", "5", "6", "7", "8", "9", "0", "minus", "equals", "backspace", "tab");
        rows(0x10, "q", "w", "e", "r", "t", "y", "u", "i", "o", "p", "leftbracket", "rightbracket", "enter",
                "leftcontrol", "a", "s", "d", "f", "g", "h", "j", "k", "l", "semicolon", "apostrophe", "grave",
                "leftshift", "backslash", "z", "x", "c", "v", "b", "n", "m", "comma", "period", "slash", "rightshift",
                "numpad_multiply", "leftalt", "space", "capslock", "f1", "f2", "f3", "f4", "f5", "f6", "f7", "f8",
                "f9", "f10", "numlock", "scrolllock", "numpad_7", "numpad_8", "numpad_9", "numpad_subtract",
                "numpad_4", "numpad_5", "numpad_6", "numpad_add", "numpad_1", "numpad_2", "numpad_3", "numpad_0",
                "numpad_decimal");
        rows(0x56, "oem_102", "f11", "f12");
        rows(0x64, "f13", "f14", "f15");
        SCANS.put("escape", 0x01);
        SCANS.put("backtick", 0x29);
        rows(EXTENDED | 0x1C, "numpad_enter", "rightcontrol");
        rows(EXTENDED | 0x47, "home", "uparrow", "pageup");
        rows(EXTENDED | 0x4F, "end", "downarrow", "pagedown", "insert", "delete");
        rows(EXTENDED | 0x5B, "leftwin", "rightwin", "apps");
        SCANS.put("numpad_divide", EXTENDED | 0x35);
        SCANS.put("rightalt", EXTENDED | 0x38);
        SCANS.put("leftarrow", EXTENDED | 0x4B);
        SCANS.put("rightarrow", EXTENDED | 0x4D);
        String[] names = { "minus", "equals", "leftbracket", "rightbracket", "backslash", "semicolon", "apostrophe",
                "grave", "backtick", "comma", "period", "slash", "hash", "plus", "lessthan", "greaterthan", "asterisk",
                "colon", "dollar", "ampersand", "circumflex", "caret", "acute", "umlaut", "tilde", "underline",
                "doublequote", "exclamationpoint", "leftparenthesis", "rightparenthesis" };
        String signs = "-=[]\\;'``,./#+<>*:$&^^\u00B4\u00A8~_\"!()";
        for (int i = 0; i < names.length; i++) {
            SIGNS.put(names[i], signs.charAt(i));
        }
    }

    private static void rows(int first, String... names) {
        for (String name : names) {
            SCANS.put(name, first++);
        }
    }

    private EliteControls() {
    }

    /** The keyboard or mouse input for a control in the ship's bindings, or null when it has none. */
    public static Control find(String control) {
        return findAll(List.of(control)).get(control);
    }

    /** The same for several controls at once; those without an input are left out. */
    public static Map<String, Control> findAll(List<String> controls) {
        return findAll(controls, EliteBindsLoader.Section.SHIP);
    }

    /** The same for controls that Elite keeps under General, such as those of its menus. */
    public static Map<String, Control> findAllGeneral(List<String> controls) {
        return findAll(controls, EliteBindsLoader.Section.GENERAL);
    }

    /** False while the bindings in use cannot be told, as with a built-in preset before Elite has been seen running. */
    public static boolean canReadBindings() {
        try {
            for (EliteBindsLoader.Section section : EliteBindsLoader.Section.values()) {
                if (EliteBindsLoader.resolveBindsFile(EliteBindsLoader.defaultBindingsDirectory(), section,
                        EliteControls::standardSchemes).isEmpty()) {
                    return false;
                }
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static Map<String, Control> findAll(List<String> controls, EliteBindsLoader.Section section) {
        try {
            Optional<Path> file = EliteBindsLoader.resolveBindsFile(EliteBindsLoader.defaultBindingsDirectory(),
                    section, EliteControls::standardSchemes);
            return file.isEmpty() ? Map.of()
                    : parse(Files.readString(file.get(), StandardCharsets.UTF_8), controls, gameLayout());
        } catch (Exception | LinkageError e) {
            System.err.println("EliteControls: could not read Elite's bindings: " + e);
            return Map.of();
        }
    }

    /**
     * Elite's built-in presets stay in the game's own folder. The running game shows where that is; it is remembered
     * for when the game is not running.
     */
    private static Path standardSchemes() {
        String known = OverlayPreferences.getEliteControlSchemesDir();
        if (!known.isEmpty() && Files.isDirectory(Path.of(known))) {
            return Path.of(known);
        }
        Path found = ProcessHandle.allProcesses().map(p -> p.info().command().orElse(""))
                .filter(c -> c.toLowerCase(Locale.ROOT).endsWith("elitedangerous64.exe"))
                .map(c -> Path.of(c).resolveSibling("ControlSchemes")).findFirst().orElse(null);
        if (found != null && !EdoTestFlags.isolateUi()) {
            OverlayPreferences.setEliteControlSchemesDir(found.toString());
        }
        return found;
    }

    static Map<String, Control> parse(String xml, List<String> controls, Layout layout) throws Exception {
        Element root = EliteBindsLoader.parse(xml).getDocumentElement();
        Map<String, Control> out = new HashMap<>();
        for (String control : controls) {
            Control c = best(root, control, layout);
            if (c != null) {
                out.put(control, c);
            }
        }
        return out;
    }

    private static Control best(Element root, String control, Layout layout) throws IOException {
        Control best = null;
        for (Element element : children(root, control)) {
            for (String name : new String[] { "Primary", "Secondary" }) {
                for (Element slot : children(element, name)) {
                    Control found = slot(slot, layout);
                    if (found != null && (best == null || rank(found) < rank(best))) {
                        best = found;
                    }
                }
            }
        }
        return best;
    }

    /** Keyboard before mouse, then the fewest keys. */
    private static int rank(Control c) {
        return (c.usesMouse() ? 100 : 0) + c.inputs().size();
    }

    private static Control slot(Element slot, Layout layout) throws IOException {
        // A key that must be held down is not one to tap.
        if (!attribute(slot, "Hold").isEmpty() && !"0".equals(attribute(slot, "Hold"))) {
            return null;
        }
        List<Element> keys = new ArrayList<>(children(slot, "Modifier"));
        keys.add(slot);
        List<Input> inputs = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (Element key : keys) {
            String token = attribute(key, "Key");
            Input input = input(attribute(key, "Device"), token, layout);
            if (input == null) {
                return null;
            }
            inputs.add(input);
            EliteKeyCodeMapper.MappedKey named = EliteKeyCodeMapper.mapKeyToken(token);
            labels.add(input.mouse() > 0 ? "Mouse " + input.mouse()
                    : named != null ? named.getDisplayLabel() : token.replaceFirst("(?i)^key_", ""));
        }
        return new Control(List.copyOf(inputs), String.join("+", labels));
    }

    private static Input input(String device, String token, Layout layout) {
        String t = token.toLowerCase(Locale.ROOT);
        if (device.equalsIgnoreCase("Mouse") && t.matches("mouse_[1-5]")) {
            return new Input(0, false, t.charAt(6) - '0');
        }
        if (!device.equalsIgnoreCase("Keyboard") || !t.startsWith("key_") || t.length() < 5) {
            return null;
        }
        String name = t.substring(4);
        Character typed = name.length() == 1 ? Character.valueOf(name.charAt(0)) : SIGNS.get(name);
        int scan = typed == null ? 0 : layout.scan(typed);
        if (scan == 0) {
            scan = SCANS.getOrDefault(name, 0);
        }
        return scan == 0 ? null : new Input(scan & 0xFF, (scan & EXTENDED) != 0, 0);
    }

    private static Layout gameLayout() {
        HWND game = EliteWindowFocus.findEliteWindow();
        int thread = game == null ? 0 : User32.INSTANCE.GetWindowThreadProcessId(game, null);
        Pointer layout = User32Ext.INSTANCE.GetKeyboardLayout(thread);
        return c -> {
            short key = User32Ext.INSTANCE.VkKeyScanExW(c, layout);
            // A sign that needs Shift or AltGr here is not the name of a key.
            return key == -1 || (key >> 8) != 0 && !Character.isDigit(c) ? 0
                    : User32Ext.INSTANCE.MapVirtualKeyExW(key & 0xFF, 0, layout);
        };
    }

    private static String attribute(Element e, String name) {
        // Elite's own files write both Key and key.
        return e.hasAttribute(name) ? e.getAttribute(name) : e.getAttribute(name.toLowerCase(Locale.ROOT));
    }

    private static List<Element> children(Element parent, String name) {
        List<Element> out = new ArrayList<>();
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node n = nodes.item(i);
            if (n instanceof Element e && e.getTagName().equals(name)) {
                out.add(e);
            }
        }
        return out;
    }
}
