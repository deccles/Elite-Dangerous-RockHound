package org.dce.ed.exobiology.scan;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GenusScanFilesTest {

    @TempDir
    Path dir;

    @Test
    void readsTheGenusesOfTheNewestScanOfThatPlanet() throws Exception {
        String line = "{\"event\":\"SAASignalsFound\",\"BodyName\":\"%s\",\"Genuses\":[{\"Genus\":\"$x;\",\"Genus_Localised\":\"%s\"}]}\n";
        Files.writeString(dir.resolve("Journal.2026-01-01T000000.01.log"), String.format(line, "A 1", "Concha")
                + String.format(line, "A 1", "Tussock") + String.format(line, "A 1 a", "Frutexa") + "{\"event\":\"SAASig");
        GenusList list = new GenusList(dir);
        assertEquals(List.of("Tussock"), list.of("A 1").genuses());
        assertNull(list.of("A 2"));
        assertNull(list.of(null));
    }

    @Test
    void matchesNamesWithReadingSlipsButNotOtherFilters() {
        List<String> genuses = List.of("Frutexa", "Tussock");
        assertEquals("Frutexa", FilterName.match("FRIJTEXA", genuses));
        assertEquals("Tussock", FilterName.match("TUSSOCK", genuses));
        assertNull(FilterName.match("ALL", genuses));
        assertNull(FilterName.match("PLANETARY MINING LOCATIONS", genuses));
        assertNull(FilterName.match("", genuses));
    }

    @Test
    void lowAngleViewsNeverReplaceGoodOnes() {
        byte[] cells = { 0, 1, 2, 3, 1, 0 };
        GenusMapBuilder.merge(cells, new byte[] { 2, 4, 1, 4, 2, 0 });
        assertArrayEquals(new byte[] { 2, 4, 2, 3, 1, 0 }, cells);
    }

    @Test
    void keepsOnlyTheNewestSetsAndNothingElseIsTouched() throws Exception {
        for (int i = 1; i <= 3; i++) {
            Files.writeString(dir.resolve("2026-01-0" + i + "_00-00-00-000_Tussock.png"), "");
        }
        Files.writeString(dir.resolve("notes.txt"), "");
        GenusScanService.prune(dir, 2);
        assertFalse(Files.exists(dir.resolve("2026-01-01_00-00-00-000_Tussock.png")));
        assertTrue(Files.exists(dir.resolve("2026-01-02_00-00-00-000_Tussock.png")));
        assertTrue(Files.exists(dir.resolve("notes.txt")));
    }
}
