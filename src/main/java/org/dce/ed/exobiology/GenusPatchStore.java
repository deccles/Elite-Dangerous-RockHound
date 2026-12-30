package org.dce.ed.exobiology;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

import org.dce.ed.EdoTestFlags;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Finds the saved genus patch maps for a planet, in {@code ~/.edo/heatmaps/<planet>/map.json}. */
public final class GenusPatchStore {

    /** Overrides the folder; tests use it, and never read the commander's own maps without it. */
    public static final String DIR_PROPERTY = "edo.heatmapDir";

    private static final Pattern UNSAFE = Pattern.compile("[^\\w .+-]", Pattern.UNICODE_CHARACTER_CLASS);

    private static final String SCANNER_FILE = "scanner.json";

    /**
     * The maps of one planet: genus name to picture file. {@code stamp} changes when they are written again.
     * {@code scanner} is the genus last selected in the surface scanner, or null.
     */
    public record Entry(String body, double radiusM, long stamp, Map<String, Path> files, ScannerGenus scanner) {
    }

    /** {@code chosen}: by the commander, rather than left there by the automatic scan. */
    public record ScannerGenus(String genus, boolean chosen, long stamp) {
    }

    private GenusPatchStore() {
    }

    /** A planet or genus name as it is used in file names. */
    public static String fileName(String name) {
        return UNSAFE.matcher(name).replaceAll("_");
    }

    /** Where the maps are, or null in tests that did not set a folder. */
    public static Path directory() {
        String dir = System.getProperty(DIR_PROPERTY);
        if (dir != null && !dir.isBlank()) {
            return Path.of(dir);
        }
        return EdoTestFlags.isolateUi() ? null : Path.of(System.getProperty("user.home", "."), ".edo", "heatmaps");
    }

    /** The planet's maps; {@code known} again when nothing changed; null when there are none. */
    public static Entry find(String body, Entry known) {
        Path dir = directory();
        if (dir == null || body == null || body.isBlank()) {
            return null;
        }
        Path folder = dir.resolve(fileName(body));
        Path index = folder.resolve("map.json");
        try {
            if (!Files.isRegularFile(index)) {
                return null;
            }
            long stamp = Files.getLastModifiedTime(index).toMillis();
            ScannerGenus scanner = scannerGenus(folder.resolve(SCANNER_FILE));
            if (known != null && known.stamp() == stamp && body.equals(known.body())) {
                return Objects.equals(scanner, known.scanner()) ? known
                        : new Entry(body, known.radiusM(), stamp, known.files(), scanner);
            }
            JsonObject o = JsonParser.parseString(Files.readString(index, StandardCharsets.UTF_8)).getAsJsonObject();
            Map<String, Path> files = new LinkedHashMap<>();
            for (Map.Entry<String, JsonElement> g : o.getAsJsonObject("genuses").entrySet()) {
                Path file = folder.resolve(g.getValue().getAsJsonObject().get("file").getAsString());
                if (Files.isRegularFile(file)) {
                    files.put(g.getKey(), file);
                }
            }
            return files.isEmpty() ? null
                    : new Entry(body, o.get("radius").getAsDouble(), stamp, Collections.unmodifiableMap(files), scanner);
        } catch (IOException | RuntimeException ex) {
            System.err.println("GenusPatchStore: could not read " + index + ": " + ex);
            return known;
        }
    }

    /** Remembers the genus selected in the surface scanner, for the map to open on. */
    public static void rememberScannerGenus(String body, String genus, boolean chosen) {
        Path dir = directory();
        if (dir == null) {
            return;
        }
        Path folder = dir.resolve(fileName(body));
        JsonObject o = new JsonObject();
        o.addProperty("genus", genus);
        o.addProperty("chosen", chosen);
        try {
            Files.createDirectories(folder);
            Path part = folder.resolve(SCANNER_FILE + ".tmp");
            Files.writeString(part, o.toString(), StandardCharsets.UTF_8);
            Files.move(part, folder.resolve(SCANNER_FILE), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ex) {
            System.err.println("GenusPatchStore: could not save the scanner's genus: " + ex);
        }
    }

    private static ScannerGenus scannerGenus(Path file) {
        try {
            if (!Files.isRegularFile(file)) {
                return null;
            }
            JsonObject o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            return new ScannerGenus(o.get("genus").getAsString(), o.get("chosen").getAsBoolean(),
                    Files.getLastModifiedTime(file).toMillis());
        } catch (IOException | RuntimeException ex) {
            return null;
        }
    }
}
