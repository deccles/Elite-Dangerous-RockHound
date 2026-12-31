package org.dce.ed.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import javax.imageio.ImageIO;
import javax.swing.JButton;
import javax.swing.JPanel;
import javax.swing.JToggleButton;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ScriptOptionsTest {

    @TempDir
    Path folder;

    private static final ScriptOption HOLD = new ScriptOption("HOLD_SPEED", "Hold approach speed", true);
    private static final ScriptOption STICK = new ScriptOption("STICK_STOPS", "Stick stops the steering", false);

    @Test
    void readsTheOptionsOfAScript_andNoneFromOthers() throws Exception {
        Path file = folder.resolve("a.json");
        Files.writeString(file, "{\"name\":\"a\",\"options\":[{\"symbol\":\"HOLD_SPEED\",\"label\":\"Hold approach speed\","
                + "\"on\":true},{\"symbol\":\"STICK_STOPS\",\"label\":\"Stick stops the steering\"},"
                + "{\"symbol\":\"no good\",\"label\":\"x\"}]}");
        assertEquals(List.of(HOLD, STICK), ScriptOption.read(file));
        Files.writeString(file, "{\"name\":\"a\"}");
        assertEquals(List.of(), ScriptOption.read(file));
        Files.writeString(file, "{\"options\":[{\"label\":\"x\"}]}");
        assertEquals(List.of(), ScriptOption.read(file));
        assertEquals(List.of(), ScriptOption.read(folder.resolve("missing.json")));
    }

    @Test
    void aTick_isSaved_andPassedToTheScript() throws Exception {
        ExecBindingsStore store = new ExecBindingsStore(folder.resolve("exec-bindings.json"));
        ExecBindingsConfig config = new ExecBindingsConfig();
        ExecBinding binding = new ExecBinding();
        binding.setProgramArgs("--play autoland");
        config.getBindings().add(binding);
        store.save(config);
        assertEquals("--play autoland", binding.launchArgs());

        ExecTriggerService service = new ExecTriggerService(store);
        SwingUtilities.invokeAndWait(() -> {
            JPanel menu = ScriptOptionsMenu.content(binding, List.of(HOLD, STICK), service, () -> false);
            JToggleButton hold = (JToggleButton) menu.getComponent(0);
            assertTrue(hold.isSelected());
            assertFalse(((JToggleButton) menu.getComponent(1)).isSelected());
            hold.doClick();
            picture(menu, "options.png");
        });
        ExecBinding saved = store.load().getBindings().get(0);
        assertEquals(binding.getId(), saved.getId());
        assertFalse(saved.isScriptOptionOn(HOLD));
        assertFalse(saved.isScriptOptionOn(STICK));
        assertEquals("--play autoland --option HOLD_SPEED=false", saved.launchArgs());
        assertEquals("--play autoland", saved.getProgramArgs());
    }

    @Test
    void theButtonKeepsRoomForItsName() throws Exception {
        String home = System.getProperty("user.home");
        Path macros = Files.createDirectories(folder.resolve(".robohound").resolve("macros"));
        Files.writeString(macros.resolve("a.json"), "{\"options\":[{\"symbol\":\"X\",\"label\":\"x\"}]}");
        ExecTriggerService service = new ExecTriggerService(new ExecBindingsStore(folder.resolve("b.json")));
        System.setProperty("user.home", folder.toString());
        try {
            SwingUtilities.invokeAndWait(() -> {
                JButton with = button("--play a", service);
                JButton without = button("--play b", service);
                assertEquals(1, with.getComponentCount());
                assertEquals(0, without.getComponentCount());
                assertEquals(without.getPreferredSize().width + ScriptOptionsMenu.width(with),
                        with.getPreferredSize().width);
                assertEquals(without.getPreferredSize().height, with.getPreferredSize().height);
                JPanel row = new JPanel();
                row.add(with);
                row.setSize(row.getPreferredSize());
                row.doLayout();
                with.doLayout();
                picture(row, "button.png");
            });
        } finally {
            System.setProperty("user.home", home);
        }
    }

    private static JButton button(String args, ExecTriggerService service) {
        ExecBinding binding = new ExecBinding();
        binding.setName("Supercruise Autoland");
        binding.setProgramArgs(args);
        return ExecOverlayButtonSupport.createActionButton(binding, service, () -> false);
    }

    private static void picture(JPanel menu, String name) {
        String to = System.getProperty("edo.test.pictures");
        if (to == null) {
            return;
        }
        menu.setSize(menu.getPreferredSize());
        menu.doLayout();
        BufferedImage image = new BufferedImage(menu.getWidth(), menu.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        menu.paint(g);
        g.dispose();
        try {
            ImageIO.write(image, "png", new File(to, name));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
