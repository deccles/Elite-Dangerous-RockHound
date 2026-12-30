package org.dce.ed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import javax.imageio.ImageIO;
import javax.swing.SwingUtilities;

import org.dce.ed.BioPatchLayer.Progress;
import org.dce.ed.exobiology.GenusPatchStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BioPatchLayerTest {

    private static final String BODY = "Test A 1";
    private static final BioPatchLayer.View VIEW =
            new BioPatchLayer.View(400, 300, 200, 150, 0.001, 0.1, 0.1, 0, 600_000);

    @TempDir
    Path dir;
    private String before;
    private final BioPatchLayer layer = new BioPatchLayer(() -> { });

    @BeforeEach
    void writeMaps() throws Exception {
        before = System.getProperty(GenusPatchStore.DIR_PROPERTY);
        System.setProperty(GenusPatchStore.DIR_PROPERTY, dir.toString());
        Path folder = Files.createDirectories(dir.resolve(BODY));
        map(folder.resolve("Frutexa.png"), 0.1, 0.1);
        map(folder.resolve("Tussock.png"), 0.1, 60.1);
        Files.writeString(folder.resolve("map.json"), "{\"radius\":600000,\"genuses\":{"
                + "\"Frutexa\":{\"file\":\"Frutexa.png\"},\"Tussock\":{\"file\":\"Tussock.png\"}}}");
    }

    @AfterEach
    void restore() {
        if (before == null) {
            System.clearProperty(GenusPatchStore.DIR_PROPERTY);
        } else {
            System.setProperty(GenusPatchStore.DIR_PROPERTY, before);
        }
    }

    @Test
    void finishingAGenusMovesOnToTheNextAndPointsAtIt() throws Exception {
        paint(BODY, Map.of("Frutexa Acus", Progress.STARTED, "Tussock Ignis", Progress.NONE), true);
        assertEquals("Frutexa", layer.selected());
        assertTrue(layer.target().here());
        paint(BODY, Map.of("Frutexa Acus", Progress.DONE, "Tussock Ignis", Progress.NONE), true);
        assertEquals("Tussock", layer.selected());
        assertEquals(60.1, layer.target().lon(), 0.5);
        assertEquals(List.of("Frutexa", "Tussock"), layer.chipNames());
    }

    @Test
    void aPickIsKeptUntilThatGenusIsDone() throws Exception {
        paint(BODY, Map.of("Frutexa Acus", Progress.STARTED), true);
        SwingUtilities.invokeAndWait(() -> {
            Rectangle r = layer.chipBounds("Tussock");
            layer.choose(layer.chipAt(new Point(r.x + 2, r.y + 2)));
        });
        paint(BODY, Map.of("Frutexa Acus", Progress.STARTED), true);
        assertEquals("Tussock", layer.selected());
        paint(BODY, Map.of("Frutexa Acus", Progress.STARTED, "Tussock Ignis", Progress.DONE), true);
        assertEquals("Frutexa", layer.selected());
    }

    @Test
    void opensOnTheGenusLastSelectedInTheScanner() throws Exception {
        GenusPatchStore.rememberScannerGenus(BODY, "Tussock", false);
        paint(BODY, Map.of("Frutexa Acus", Progress.STARTED), true);
        assertEquals("Tussock", layer.selected());
        paint(BODY, Map.of("Frutexa Acus", Progress.STARTED, "Tussock Ignis", Progress.DONE), true);
        assertEquals("Frutexa", layer.selected());
    }

    @Test
    void aFinishedGenusLeftInTheScannerIsNotOpened() throws Exception {
        GenusPatchStore.rememberScannerGenus(BODY, "Tussock", true);
        paint(BODY, Map.of("Tussock Ignis", Progress.DONE), true);
        assertEquals("Frutexa", layer.selected());
    }

    @Test
    void choosingTheShownGenusKeepsItShown() throws Exception {
        paint(BODY, Map.of(), true);
        for (int i = 0; i < 3; i++) {
            SwingUtilities.invokeAndWait(() -> layer.choose("Tussock"));
            assertEquals("Tussock", layer.selected());
        }
    }

    @Test
    void finishingEveryGenusStillShowsTheLastOne() throws Exception {
        paint(BODY, Map.of("Frutexa Acus", Progress.DONE, "Tussock Ignis", Progress.STARTED), true);
        assertEquals("Tussock", layer.selected());
        paint(BODY, Map.of("Frutexa Acus", Progress.DONE, "Tussock Ignis", Progress.DONE), true);
        assertEquals("Tussock", layer.selected());
    }

    @Test
    void aPlanetWithoutMapsShowsNothing() throws Exception {
        paint(BODY, Map.of(), true);
        assertNotNull(layer.selected());
        paint("Test A 2", Map.of(), false);
        assertNull(layer.selected());
        assertTrue(layer.chipNames().isEmpty());
    }

    private void paint(String body, Map<String, Progress> progress, boolean untilReady) throws Exception {
        boolean[] ready = new boolean[1];
        for (int i = 0; i < 100 && !ready[0]; i++) {
            SwingUtilities.invokeAndWait(() -> {
                Graphics2D g = new BufferedImage(400, 300, BufferedImage.TYPE_INT_ARGB).createGraphics();
                layer.update(body, progress);
                layer.paintPatches(g, VIEW);
                layer.paintControls(g, VIEW);
                g.dispose();
                ready[0] = !untilReady || layer.ready();
            });
            Thread.sleep(20);
        }
        assertTrue(ready[0], "maps did not load");
    }

    private static void map(Path file, double lat, double lon) throws Exception {
        BufferedImage im = new BufferedImage(720, 360, BufferedImage.TYPE_BYTE_GRAY);
        for (int y = 0; y < 360; y++) {
            for (int x = 0; x < 720; x++) {
                im.getRaster().setSample(x, y, 0, 1);
            }
        }
        im.getRaster().setSample((int) ((lon + 180) * 2), (int) ((90 - lat) * 2), 0, 3);
        ImageIO.write(im, "png", file.toFile());
    }
}
