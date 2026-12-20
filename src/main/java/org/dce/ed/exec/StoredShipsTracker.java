package org.dce.ed.exec;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.dce.ed.ShipTypeNames;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Where the commander's other ships are stored, from the journal: the shipyard's list ({@code StoredShips}) and the
 * swaps, sales and transfers since. A carrier keeps its market id when it jumps, so its ships move with it.
 */
public final class StoredShipsTracker {

    /** @param typeName as the game shows it ("Type-9 Heavy"); {@code name} is the commander's own, or "" */
    public record Ship(int id, String typeName, String name) {
    }

    private record Stored(Ship ship, long marketId) {
    }

    private static final long IN_TRANSIT = 0L;

    private final Map<Integer, Stored> stored = new HashMap<>();
    private final Map<Integer, String> names = new HashMap<>();
    private long dockedAt;
    private Ship current;

    /** The ships that can be switched to at the station or carrier where the commander is docked, by type name. */
    public synchronized List<Ship> here() {
        List<Ship> out = new ArrayList<>();
        if (dockedAt != 0L) {
            for (Stored s : stored.values()) {
                if (s.marketId() == dockedAt) {
                    out.add(s.ship());
                }
            }
        }
        out.sort(Comparator.comparing(Ship::typeName, String.CASE_INSENSITIVE_ORDER).thenComparingInt(Ship::id));
        return out;
    }

    /** The ship being flown, as a row that only tells, or nothing when the journal has not named it. */
    public synchronized List<PickItem> currentChoice() {
        if (current == null) {
            return List.of();
        }
        return List.of(new PickItem("Current: " + current.typeName()
                + (current.name().isEmpty() ? "" : " (" + current.name() + ")"), null, List.of()));
    }

    /**
     * {@link #here()} as rows to pick from. One row per type: the shipyard is searched by type, so two ships of one
     * type cannot be told apart.
     */
    public List<PickItem> choices() {
        Map<String, List<Ship>> byType = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Ship s : here()) {
            byType.computeIfAbsent(s.typeName(), k -> new ArrayList<>()).add(s);
        }
        List<PickItem> out = new ArrayList<>();
        byType.forEach((type, ships) -> {
            String extra = ships.size() > 1 ? " (" + ships.size() + " here)"
                    : ships.get(0).name().isEmpty() ? "" : " (" + ships.get(0).name() + ")";
            out.add(new PickItem(type + extra, type, List.of()));
        });
        return out;
    }

    public synchronized void observe(JsonObject e) {
        switch (text(e, "event")) {
            case "StoredShips" -> {
                stored.clear();
                for (JsonObject s : objects(e, "ShipsHere")) {
                    store(s, number(e, "MarketID"));
                }
                for (JsonObject s : objects(e, "ShipsRemote")) {
                    store(s, flag(s, "InTransit") ? IN_TRANSIT : number(s, "ShipMarketID"));
                }
            }
            case "ShipyardSwap", "ShipyardBuy" -> {
                stored.remove((int) number(e, "ShipID"));
                stored.remove((int) number(e, "SellShipID"));
                if (e.has("StoreShipID")) {
                    int id = (int) number(e, "StoreShipID");
                    put(id, ShipTypeNames.display(text(e, "StoreOldShip")), names.getOrDefault(id, ""),
                            number(e, "MarketID"));
                }
            }
            case "ShipyardSell" -> stored.remove((int) number(e, "SellShipID"));
            case "ShipyardTransfer" -> {
                Stored was = stored.get((int) number(e, "ShipID"));
                if (was != null) {
                    stored.put(was.ship().id(), new Stored(was.ship(), IN_TRANSIT)); // until the shipyard lists it
                }
            }
            case "Loadout" -> {
                int id = (int) number(e, "ShipID");
                names.put(id, text(e, "ShipName"));
                current = new Ship(id, ShipTypeNames.display(text(e, "Ship")), text(e, "ShipName"));
            }
            case "SetUserShipName" -> {
                int id = (int) number(e, "ShipID");
                names.put(id, text(e, "UserShipName"));
                if (current != null && current.id() == id) {
                    current = new Ship(id, current.typeName(), text(e, "UserShipName"));
                }
            }
            case "Docked" -> dockedAt = number(e, "MarketID");
            case "Undocked" -> dockedAt = 0L;
            case "Location", "CarrierJump" -> dockedAt = flag(e, "Docked") ? number(e, "MarketID") : 0L;
            default -> {
            }
        }
    }

    private void store(JsonObject s, long marketId) {
        String type = text(s, "ShipType");
        String shown = text(s, "ShipType_Localised");
        ShipTypeNames.learn(type, shown); // the game's spelling, for events that give only the type
        if (!type.isEmpty()) {
            put((int) number(s, "ShipID"), shown.isEmpty() ? ShipTypeNames.display(type) : shown, text(s, "Name"),
                    marketId);
        }
    }

    private void put(int id, String typeName, String name, long marketId) {
        stored.put(id, new Stored(new Ship(id, typeName, name), marketId));
    }

    private static List<JsonObject> objects(JsonObject e, String key) {
        List<JsonObject> out = new ArrayList<>();
        if (e.get(key) instanceof JsonArray array) {
            for (JsonElement item : array) {
                if (item.isJsonObject()) {
                    out.add(item.getAsJsonObject());
                }
            }
        }
        return out;
    }

    private static String text(JsonObject e, String key) {
        return e.has(key) && e.get(key).isJsonPrimitive() ? e.get(key).getAsString().trim() : "";
    }

    private static long number(JsonObject e, String key) {
        return e.has(key) && e.get(key).isJsonPrimitive() && e.get(key).getAsJsonPrimitive().isNumber()
                ? e.get(key).getAsLong() : -1L;
    }

    private static boolean flag(JsonObject e, String key) {
        return e.has(key) && e.get(key).isJsonPrimitive() && e.get(key).getAsBoolean();
    }
}
