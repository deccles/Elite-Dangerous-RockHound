package org.dce.ed.exec;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

/**
 * Something that can be ticked for a script, as its RoboHound file lists it under {@code options}.
 *
 * @param symbol its name in the script
 * @param label  shown beside the tick box
 * @param on     whether it is ticked until the player chooses
 */
record ScriptOption(String symbol, String label, boolean on) {

    static final String SYMBOL = "[A-Z0-9_]+";

    /** The options of the script that {@code binding} plays; empty when it has none or cannot be read. */
    static List<ScriptOption> of(ExecBinding binding) {
        String script = ExecTriggerService.playScriptName(binding.getProgramArgs());
        if (script == null || !script.matches("[\\w -]+")) {
            return List.of();
        }
        return read(Path.of(System.getProperty("user.home", "."), ".robohound", "macros", script + ".json"));
    }

    static List<ScriptOption> read(Path file) {
        List<ScriptOption> options = new ArrayList<>();
        if (!Files.isRegularFile(file)) {
            return options;
        }
        try (Reader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            JsonObject script = JsonParser.parseReader(in).getAsJsonObject();
            if (script.has("options")) {
                for (JsonElement e : script.getAsJsonArray("options")) {
                    JsonObject o = e.getAsJsonObject();
                    String symbol = o.get("symbol").getAsString();
                    if (symbol.matches(SYMBOL)) {
                        options.add(new ScriptOption(symbol, o.get("label").getAsString(),
                                o.has("on") && o.get("on").getAsBoolean()));
                    }
                }
            }
        } catch (IOException | JsonParseException | IllegalStateException | ClassCastException
                | NullPointerException | UnsupportedOperationException e) {
            System.err.println("[EDO] No options read from " + file + ": " + e);
            return List.of();
        }
        return options;
    }
}
