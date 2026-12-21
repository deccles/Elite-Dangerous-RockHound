package org.dce.ed.route;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * A carrier route to a system Spansh has not heard of yet: Spansh routes to a system it knows in the same
 * procedurally named cube (a few dozen light years at most from it), and the system itself is the last jump.
 * The game finds any system by name, so that jump is booked like any other.
 */
public final class UnknownSystemHop {

    /** "Sector AB-C d12-34": the sector, the cube's letters, its size letter, then optional n- and the number. */
    private static final Pattern PROCEDURAL = Pattern.compile("(?i)^(.+ [a-z]{2}-[a-z] [a-h])(\\d+-)?\\d+$");

    private UnknownSystemHop() {
    }

    /** The part of {@code name} that every system in its cube shares, e.g. "Lysoosms KH-T c4-"; null if none. */
    public static String cube(String name) {
        if (name == null) {
            return null;
        }
        Matcher m = PROCEDURAL.matcher(name.trim());
        if (!m.matches()) {
            return null;
        }
        return m.group(1) + (m.group(2) == null ? "" : m.group(2));
    }

    /**
     * From Spansh's name suggestions ({@code min_max} entries with name, id64, x, y, z), a known system in the
     * same cube as {@code name}; null when there is none.
     */
    public static JsonObject neighbour(String suggestionsJson, String name) {
        String cube = cube(name);
        if (cube == null || suggestionsJson == null || suggestionsJson.isBlank()) {
            return null;
        }
        try {
            JsonObject root = JsonParser.parseString(suggestionsJson).getAsJsonObject();
            if (!root.has("min_max") || !root.get("min_max").isJsonArray()) {
                return null;
            }
            String prefix = cube.toLowerCase(Locale.ROOT);
            String self = name.trim().toLowerCase(Locale.ROOT);
            for (JsonElement e : root.getAsJsonArray("min_max")) {
                if (!e.isJsonObject()) {
                    continue;
                }
                JsonObject o = e.getAsJsonObject();
                String n = o.has("name") ? o.get("name").getAsString().trim().toLowerCase(Locale.ROOT) : "";
                if (n.startsWith(prefix) && !n.equals(self) && n.substring(prefix.length()).matches("\\d+")
                        && o.has("id64")) {
                    return o;
                }
            }
        } catch (RuntimeException ex) {
            return null;
        }
        return null;
    }

    /** Adds {@code name} as the route's last jump, wherever Spansh put the jumps. */
    public static void appendJump(JsonObject root, String name) {
        JsonArray jumps = jumps(root);
        if (jumps == null) {
            return;
        }
        JsonObject last = new JsonObject();
        last.addProperty("name", name.trim());
        jumps.add(last);
    }

    /** A route of one jump, from {@code fromName} (where the carrier is) to {@code to}. */
    public static JsonObject oneJump(String fromName, long fromId64, String to) {
        JsonObject from = new JsonObject();
        from.addProperty("name", fromName);
        from.addProperty("id64", fromId64);
        JsonArray jumps = new JsonArray();
        jumps.add(from);
        JsonObject root = new JsonObject();
        root.add("jumps", jumps);
        appendJump(root, to);
        return root;
    }

    private static JsonArray jumps(JsonObject root) {
        if (root == null) {
            return null;
        }
        for (String key : new String[] { "result", "parameters" }) {
            if (root.has(key) && root.get(key).isJsonObject()) {
                JsonObject o = root.getAsJsonObject(key);
                if (o.has("jumps") && o.get("jumps").isJsonArray()) {
                    return o.getAsJsonArray("jumps");
                }
            }
        }
        return root.has("jumps") && root.get("jumps").isJsonArray() ? root.getAsJsonArray("jumps") : null;
    }
}
