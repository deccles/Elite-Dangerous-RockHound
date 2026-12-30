package org.dce.ed.exobiology;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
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

    /** The maps of one planet: genus name to picture file. {@code stamp} changes when they are written again. */
    public record Entry(String body, double radiusM, long stamp, Map<String, Path> files) {
    }

    private GenusPatchStore() {
    }

    static Path directory() {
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
        Path folder = dir.resolve(UNSAFE.matcher(body).replaceAll("_"));
        Path index = folder.resolve("map.json");
        try {
            if (!Files.isRegularFile(index)) {
                return null;
            }
            long stamp = Files.getLastModifiedTime(index).toMillis();
            if (known != null && known.stamp() == stamp && body.equals(known.body())) {
                return known;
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
                    : new Entry(body, o.get("radius").getAsDouble(), stamp, Collections.unmodifiableMap(files));
        } catch (IOException | RuntimeException ex) {
            System.err.println("GenusPatchStore: could not read " + index + ": " + ex);
            return known;
        }
    }
}
