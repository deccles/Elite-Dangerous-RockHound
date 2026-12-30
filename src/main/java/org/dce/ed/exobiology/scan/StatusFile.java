package org.dce.ed.exobiology.scan;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Reads Elite's Status.json together with the time it was written, which places a picture between two readings. */
final class StatusFile {

    static final long SUPERCRUISE = 0x10;
    static final long ANALYSIS_MODE = 0x8000000;
    /** GuiFocus while the surface scanner is open. */
    static final int SCANNER = 10;

    record Reading(String text, JsonObject json, Instant written) {

        boolean has(String key) {
            JsonElement e = json.get(key);
            return e != null && !e.isJsonNull();
        }

        double number(String key) {
            return has(key) ? json.get(key).getAsDouble() : 0;
        }

        String bodyName() {
            return has("BodyName") ? json.get("BodyName").getAsString() : null;
        }

        String destination() {
            return has("Destination") && json.getAsJsonObject("Destination").has("Name")
                    ? json.getAsJsonObject("Destination").get("Name").getAsString() : null;
        }

        boolean flag(long bit) {
            return has("Flags") && (json.get("Flags").getAsLong() & bit) != 0;
        }

        int guiFocus() {
            return (int) number("GuiFocus");
        }

        boolean inScanner() {
            return guiFocus() == SCANNER;
        }

        boolean hasPosition() {
            return has("Latitude") && has("Longitude") && has("Altitude") && has("PlanetRadius");
        }

        /** The selected fire group as the HUD shows it, A to H. */
        char fireGroup() {
            return (char) ('A' + (int) number("FireGroup"));
        }
    }

    private final Path path;

    StatusFile(Path path) {
        this.path = path;
    }

    Instant written() throws IOException {
        return Files.getLastModifiedTime(path).toInstant();
    }

    /** The game may be part way through writing the file, so this tries until it parses. */
    Reading read() throws IOException, InterruptedException {
        for (int i = 0; i < 20; i++) {
            try {
                Instant at = written();
                String text = Files.readString(path, StandardCharsets.UTF_8);
                if (!text.isBlank() && JsonParser.parseString(text) instanceof JsonObject o && o.has("Flags")
                        && written().equals(at)) {
                    return new Reading(text, o, at);
                }
            } catch (IOException | RuntimeException e) {
                // being written; try again
            }
            Thread.sleep(10);
        }
        throw new IOException("Could not read " + path.getFileName());
    }
}
