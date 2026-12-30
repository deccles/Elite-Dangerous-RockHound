package org.dce.ed.binds;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Document;
import org.xml.sax.InputSource;

/**
 * Finds and reads Elite Dangerous {@code .binds} files; {@link EliteControls} looks up what a control is bound to.
 */
public final class EliteBindsLoader {

    private EliteBindsLoader() {
    }

    /** Default Windows bindings directory. */
    public static Path defaultBindingsDirectory() {
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData == null || localAppData.isBlank()) {
            return null;
        }
        return Path.of(localAppData, "Frontier Developments", "Elite Dangerous", "Options", "Bindings");
    }

    /**
     * Resolves the active binds file under {@code bindingsDir} using {@code StartPreset*} start files
     * when present; otherwise picks the newest {@code *.binds}.
     */
    public static Optional<Path> resolveActiveBindsFile(Path bindingsDir) throws IOException {
        if (bindingsDir == null || !Files.isDirectory(bindingsDir)) {
            return Optional.empty();
        }
        Optional<Path> fromPreset = resolveFromStartPreset(bindingsDir);
        if (fromPreset.isPresent()) {
            return fromPreset;
        }
        Path newest = null;
        long newestMtime = Long.MIN_VALUE;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(bindingsDir, "*.binds")) {
            for (Path p : stream) {
                if (!Files.isRegularFile(p)) {
                    continue;
                }
                long m = Files.getLastModifiedTime(p).toMillis();
                if (newest == null || m > newestMtime) {
                    newest = p;
                    newestMtime = m;
                }
            }
        }
        return Optional.ofNullable(newest);
    }

    /** The parts of Elite's controls that can each have their own preset, in the order of the start file's lines. */
    enum Section {
        /** Includes the menus. */
        GENERAL,
        SHIP
    }

    /**
     * The bindings Elite uses for a part of its controls, or empty when they cannot be told for sure: a guess would press the wrong
     * keys. {@code standardSchemes} gives the folder of Elite's built-in presets, or null.
     */
    static Optional<Path> resolveBindsFile(Path bindingsDir, Section section, Supplier<Path> standardSchemes)
            throws IOException {
        if (bindingsDir == null || !Files.isDirectory(bindingsDir)) {
            return Optional.empty();
        }
        String preset = startPreset(bindingsDir, section);
        if (preset == null) {
            return resolveActiveBindsFile(bindingsDir);
        }
        Optional<Path> own = newestOfPreset(bindingsDir, preset);
        return own.isPresent() ? own : newestOfPreset(standardSchemes.get(), preset);
    }

    private static Optional<Path> resolveFromStartPreset(Path bindingsDir) throws IOException {
        String preset = startPreset(bindingsDir, Section.SHIP);
        return preset == null ? Optional.empty() : newestOfPreset(bindingsDir, preset);
    }

    /**
     * The preset in use. Since Odyssey the file is {@code StartPreset.4.start} with a line each for general, ship,
     * SRV and on-foot controls; older ones have one line. The newest file is the one the game last wrote.
     */
    private static String startPreset(Path bindingsDir, Section section) throws IOException {
        Path newest = null;
        long at = Long.MIN_VALUE;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(bindingsDir, "StartPreset*.start")) {
            for (Path p : stream) {
                long m = Files.getLastModifiedTime(p).toMillis();
                if (newest == null || m > at) {
                    newest = p;
                    at = m;
                }
            }
        }
        if (newest == null) {
            return null;
        }
        List<String> lines = Files.readString(newest, StandardCharsets.UTF_8).replace("\uFEFF", "").lines()
                .map(String::trim).filter(s -> !s.isEmpty() && !s.startsWith("<")).toList();
        return lines.isEmpty() ? null : lines.get(lines.size() > 1 ? section.ordinal() : 0);
    }

    /** {@code Custom.binds} or {@code Custom.4.2.binds}, but not {@code Custom Old.4.2.binds}. */
    private static Optional<Path> newestOfPreset(Path dir, String preset) throws IOException {
        if (dir == null || !Files.isDirectory(dir)) {
            return Optional.empty();
        }
        Pattern name = Pattern.compile(Pattern.quote(preset) + "(\\.\\d+)*\\.binds", Pattern.CASE_INSENSITIVE);
        Path best = null;
        long bestM = Long.MIN_VALUE;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.binds")) {
            for (Path p : stream) {
                long m = Files.getLastModifiedTime(p).toMillis();
                if (name.matcher(p.getFileName().toString()).matches() && (best == null || m > bestM)) {
                    best = p;
                    bestM = m;
                }
            }
        }
        return Optional.ofNullable(best);
    }

    static Document parse(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(false);
        factory.setExpandEntityReferences(false);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        try (Reader reader = new StringReader(xml.substring(Math.max(0, xml.indexOf('<'))))) { // past a byte order mark
            return factory.newDocumentBuilder().parse(new InputSource(reader));
        }
    }
}
