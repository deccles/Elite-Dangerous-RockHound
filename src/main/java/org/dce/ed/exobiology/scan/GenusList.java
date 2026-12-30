package org.dce.ed.exobiology.scan;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Which genuses grow on a planet, from the journal's newest probe result ({@code SAASignalsFound}) for it. */
final class GenusList {

    private static final int JOURNALS = 20;
    private static final long LOOK_AGAIN_NANOS = 3_000_000_000L;

    record Planet(String body, List<String> genuses) {
    }

    private record Missing(long at) {
    }

    private final Path journalDir;
    private final Map<String, Planet> found = new HashMap<>();
    private final Map<String, Missing> missing = new HashMap<>();

    GenusList(Path journalDir) {
        this.journalDir = journalDir;
    }

    /** The planet's genuses, or null when it is not mapped. A "no" is checked again, in case it is being mapped. */
    Planet of(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        Planet known = found.get(body);
        if (known != null) {
            return known;
        }
        Missing no = missing.get(body);
        if (no != null && System.nanoTime() - no.at() < LOOK_AGAIN_NANOS) {
            return null;
        }
        Planet p = search(body, no == null ? JOURNALS : 1);
        if (p == null) {
            missing.put(body, new Missing(System.nanoTime()));
        } else {
            found.put(body, p);
        }
        return p;
    }

    private Planet search(String body, int journals) {
        List<Path> newest;
        try (Stream<Path> files = Files.list(journalDir)) {
            newest = files.filter(p -> p.getFileName().toString().matches("Journal\\..*\\.log"))
                    .sorted(Comparator.comparingLong((Path p) -> p.toFile().lastModified()).reversed())
                    .limit(journals).toList();
        } catch (IOException e) {
            return null;
        }
        for (Path file : newest) {
            Planet last = null;
            try (BufferedReader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                for (String line = in.readLine(); line != null; line = in.readLine()) {
                    if (line.contains("\"SAASignalsFound\"") && line.contains(body)) {
                        Planet p = parse(line);
                        if (p != null && p.body().equals(body)) {
                            last = p;
                        }
                    }
                }
            } catch (IOException e) {
                System.err.println("GenusList: could not read " + file.getFileName() + ": " + e);
            }
            if (last != null) {
                return last;
            }
        }
        return null;
    }

    /** Null for a line without genuses, or one the game has not finished writing. */
    static Planet parse(String line) {
        try {
            JsonObject o = JsonParser.parseString(line).getAsJsonObject();
            List<String> names = new ArrayList<>();
            if (o.has("Genuses")) {
                for (JsonElement e : o.getAsJsonArray("Genuses")) {
                    names.add(e.getAsJsonObject().get("Genus_Localised").getAsString());
                }
            }
            return names.isEmpty() ? null : new Planet(o.get("BodyName").getAsString(), List.copyOf(names));
        } catch (RuntimeException e) {
            return null;
        }
    }
}
