package org.dce.ed.binds;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Optional;

import org.dce.ed.binds.EliteControls.Control;
import org.dce.ed.binds.EliteControls.Input;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EliteControlsTest {

    private static final EliteControls.Layout US_PLACES = c -> 0;

    @TempDir
    Path dir;

    @Test
    void prefersKeyboardOverMouseAndFewerKeys() throws Exception {
        assertEquals("E", find(slot("Primary", "Keyboard", "Key_W", "Key_LeftControl") + slot("Secondary", "Keyboard", "Key_E")).label());
        assertEquals("Ctrl+W", find(slot("Primary", "Mouse", "Mouse_1") + slot("Secondary", "Keyboard", "Key_W", "Key_LeftControl")).label());
    }

    @Test
    void usesTheMouseWhenThereIsNoKey() throws Exception {
        Control c = find(slot("Primary", "Mouse", "Mouse_1") + slot("Secondary", "GamePad", "Pos_GamePad_RTrigger"));
        assertTrue(c.usesMouse());
        assertEquals(List.of(new Input(0, false, 1)), c.inputs());
        assertNull(find(slot("Primary", "Mouse", "Pos_Mouse_ZAxis")));
    }

    @Test
    void controllerOnlyHeldAndUnboundControlsHaveNone() throws Exception {
        assertNull(find(slot("Primary", "GamePad", "GamePad_Back") + slot("Secondary", "{NoDevice}", "")));
        assertNull(find(slot("Primary", "Keyboard", "Key_E").replace(" Key=", " Hold=\"1\" Key=")));
        assertNull(find("<Primary Device=\"Keyboard\" Key=\"Key_E\"><Modifier Device=\"GamePad\" Key=\"GamePad_FaceLeft\"/></Primary>"));
        assertNull(EliteControls.parse("<Root/>", List.of("Test"), US_PLACES).get("Test"));
    }

    @Test
    void menusFollowTheGeneralPresetAndTheShipItsOwn() throws Exception {
        Files.writeString(dir.resolve("StartPreset.4.start"), "Menus\nShip\nShip\nFeet");
        for (String preset : List.of("Menus", "Ship", "Feet")) {
            Files.writeString(dir.resolve(preset + ".4.2.binds"), "<Root/>");
        }
        assertEquals(Optional.of(dir.resolve("Menus.4.2.binds")),
                EliteBindsLoader.resolveBindsFile(dir, EliteBindsLoader.Section.GENERAL, () -> null));
        assertEquals(Optional.of(dir.resolve("Ship.4.2.binds")),
                EliteBindsLoader.resolveBindsFile(dir, EliteBindsLoader.Section.SHIP, () -> null));
        Files.writeString(dir.resolve("StartPreset.4.start"), "Feet");
        assertEquals(Optional.of(dir.resolve("Feet.4.2.binds")),
                EliteBindsLoader.resolveBindsFile(dir, EliteBindsLoader.Section.GENERAL, () -> null));
    }

    @Test
    void readsEveryKindOfKey() throws Exception {
        assertEquals(new Input(0x1C, false, 0), key("Key_Enter", US_PLACES));
        assertEquals(new Input(0x1C, true, 0), key("Key_Numpad_Enter", US_PLACES));
        assertEquals(new Input(0x1D, true, 0), key("Key_RightControl", US_PLACES));
        assertEquals(new Input(0x1A, false, 0), key("Key_LeftBracket", US_PLACES));
        assertEquals(new Input(0x53, true, 0), key("Key_Delete", US_PLACES));
        assertEquals(new Input(0x44, false, 0), key("Key_F10", US_PLACES));
        assertEquals(new Input(0x58, false, 0), key("Key_F12", US_PLACES));
        assertEquals(new Input(0x32, false, 0), key("Key_M", US_PLACES));
        assertNull(find(slot("Primary", "Keyboard", "Key_Nonsense")));
    }

    @Test
    void readsFilesThatStartWithAByteOrderMark() throws Exception {
        assertEquals("E", EliteControls.parse("\uFEFF<Root><Test>" + slot("Primary", "Keyboard", "Key_E")
                + "</Test></Root>", List.of("Test"), US_PLACES).get("Test").label());
    }

    @Test
    void lettersFollowTheKeyboardLayout() throws Exception {
        EliteControls.Layout french = c -> c == 'a' ? 0x10 : c == '\u00E9' ? 0x03 : 0;
        assertEquals(new Input(0x10, false, 0), key("Key_A", french));
        assertEquals(new Input(0x03, false, 0), key("Key_\u00C9", french));
        assertEquals(new Input(0x1E, false, 0), key("Key_A", US_PLACES));
    }

    @Test
    void usesTheShipPresetNotTheNewestFile() throws Exception {
        write("StartPreset.start", "Old", 1);
        write("StartPreset.4.start", "General\nShip\nSrv\nFoot", 2);
        write("Ship.4.0.binds", "", 3);
        write("Ship.4.2.binds", "", 4);
        write("Ship Backup.4.2.binds", "", 5);
        write("Foot.4.2.binds", "", 6);
        assertEquals(Optional.of(dir.resolve("Ship.4.2.binds")), EliteBindsLoader.resolveBindsFile(dir, EliteBindsLoader.Section.SHIP, () -> null));
        assertEquals(Optional.of(dir.resolve("Ship.4.2.binds")), EliteBindsLoader.resolveActiveBindsFile(dir));
    }

    @Test
    void findsElitesOwnPresetsAndNeverGuesses() throws Exception {
        write("StartPreset.4.start", "KeyboardMouseOnly\nKeyboardMouseOnly\nKeyboardMouseOnly\nKeyboardMouseOnly", 1);
        write("Custom.4.2.binds", "", 2);
        Path schemes = Files.createDirectory(dir.resolve("schemes"));
        Path own = Files.writeString(schemes.resolve("KeyboardMouseOnly.binds"), "");
        assertEquals(Optional.of(own), EliteBindsLoader.resolveBindsFile(dir, EliteBindsLoader.Section.SHIP, () -> schemes));
        assertEquals(Optional.empty(), EliteBindsLoader.resolveBindsFile(dir, EliteBindsLoader.Section.SHIP, () -> null));
    }

    private void write(String name, String text, int age) throws Exception {
        Files.setLastModifiedTime(Files.writeString(dir.resolve(name), text), FileTime.fromMillis(1_000_000L * age));
    }

    private static Input key(String token, EliteControls.Layout layout) throws Exception {
        return EliteControls.parse("<Root><Test>" + slot("Primary", "Keyboard", token) + "</Test></Root>", List.of("Test"), layout).get("Test").inputs().get(0);
    }

    private static Control find(String slots) throws Exception {
        return EliteControls.parse("<Root><Test>" + slots + "</Test></Root>", List.of("Test"), US_PLACES).get("Test");
    }

    private static String slot(String slot, String device, String key, String... modifiers) {
        StringBuilder s = new StringBuilder("<" + slot + " Device=\"" + device + "\" Key=\"" + key + "\">");
        for (String m : modifiers) {
            s.append("<Modifier Device=\"Keyboard\" Key=\"").append(m).append("\"/>");
        }
        return s + "</" + slot + ">";
    }
}
