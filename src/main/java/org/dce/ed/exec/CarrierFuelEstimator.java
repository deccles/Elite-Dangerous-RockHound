package org.dce.ed.exec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonObject;

/**
 * The owned fleet carrier's tank level now. Elite writes it only in {@code CarrierStats} (carrier management opened)
 * and {@code CarrierDepositFuel}; what each jump since then burned is worked out from its distance, the carrier's
 * load and the fuel in the tank.
 */
public final class CarrierFuelEstimator {

    /** A fleet carrier's tank, in tons. */
    public static final int TANK = 1000;
    /** Mass of the carrier itself, and its capacity (assumed used when not known, so fuel is not overstated). */
    private static final int CARRIER_MASS = 25_000;
    private static final double MAX_JUMP_LY = 500.0;
    private static final int REMEMBERED_SYSTEMS = 5_000;

    private record Leg(long from, long to) {
    }

    private final Map<Long, double[]> positions = new LinkedHashMap<>() {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, double[]> eldest) {
            return size() > REMEMBERED_SYSTEMS;
        }
    };
    /** Jumps since the last reported level. */
    private final List<Leg> legs = new ArrayList<>();
    private long carrierId;
    private long systemAddress;
    private int reportedLevel = -1;
    private int usedCapacity = CARRIER_MASS;
    private String latest = "";

    /** Takes in any journal event, in order; {@code ownedCarrierId} is 0 while it is not known. */
    public synchronized void observe(JsonObject raw, long ownedCarrierId) {
        String event = text(raw, "event");
        if (event == null) {
            return;
        }
        rememberPosition(raw);
        switch (event) {
            case "CarrierStats", "CarrierLocation", "CarrierJump", "CarrierDepositFuel" -> {
                // below
            }
            default -> {
                return;
            }
        }
        String type = text(raw, "CarrierType");
        if (type != null && !type.equals("FleetCarrier")) {
            return; // a squadron's
        }
        long id = number(raw, event.equals("CarrierJump") ? "MarketID" : "CarrierID");
        if (ownedCarrierId != 0L) {
            carrierId = ownedCarrierId;
        } else if (carrierId == 0L && event.equals("CarrierStats")) {
            carrierId = id; // only the owner gets these
        }
        String at = text(raw, "timestamp");
        if (id == 0L || id != carrierId || at != null && at.compareTo(latest) < 0) {
            return; // another carrier's, or an event replayed after newer ones
        }
        latest = at == null ? latest : at;
        switch (event) {
            case "CarrierStats" -> {
                int fuel = CarrierFuelTracker.fuelLevelFromJson(raw);
                if (fuel >= 0) {
                    report(fuel);
                }
                if (raw.has("SpaceUsage") && raw.get("SpaceUsage").isJsonObject()) {
                    JsonObject space = raw.getAsJsonObject("SpaceUsage");
                    if (space.has("TotalCapacity") && space.has("FreeSpace")) {
                        usedCapacity = (int) (number(space, "TotalCapacity") - number(space, "FreeSpace"));
                    }
                }
            }
            case "CarrierDepositFuel" -> {
                if (raw.has("Total")) {
                    report((int) number(raw, "Total"));
                }
            }
            default -> {
                // CarrierLocation when it jumps, CarrierJump about a minute later (only when aboard).
                long to = number(raw, "SystemAddress");
                if (to != 0L) {
                    if (systemAddress != 0L && to != systemAddress) {
                        legs.add(new Leg(systemAddress, to));
                    }
                    systemAddress = to;
                }
            }
        }
    }

    private void report(int level) {
        reportedLevel = level;
        legs.clear();
    }

    /** Tons in the tank now, or -1 when Elite has not reported a level yet. */
    public synchronized int level() {
        if (reportedLevel < 0) {
            return -1;
        }
        int fuel = reportedLevel;
        for (Leg leg : legs) {
            fuel = Math.max(0, fuel - burned(distance(leg), usedCapacity, fuel));
        }
        return fuel;
    }

    /** Tons that fill the tank, or -1 when that is not known. */
    public synchronized int needed() {
        int level = level();
        return level < 0 ? -1 : Math.max(0, TANK - level);
    }

    /** Tritium burned by a jump; right to the ton for over 9 in 10 recorded jumps. */
    static int burned(double ly, int usedCapacity, int fuel) {
        // Further than one jump: several, of which the stops between were not seen.
        double jumps = Math.max(1, Math.ceil(ly / MAX_JUMP_LY));
        return (int) Math.round(5 * jumps + ly * (CARRIER_MASS + usedCapacity + fuel) / 200_000.0);
    }

    /** A full-length jump when either end's position is not known: too much tritium rather than too little. */
    private double distance(Leg leg) {
        double[] a = positions.get(leg.from());
        double[] b = positions.get(leg.to());
        if (a == null || b == null) {
            return MAX_JUMP_LY;
        }
        return Math.sqrt(Math.pow(a[0] - b[0], 2) + Math.pow(a[1] - b[1], 2) + Math.pow(a[2] - b[2], 2));
    }

    private void rememberPosition(JsonObject raw) {
        long address = number(raw, "SystemAddress");
        if (address == 0L || !raw.has("StarPos") || !raw.get("StarPos").isJsonArray()
                || raw.getAsJsonArray("StarPos").size() < 3) {
            return;
        }
        try {
            double[] pos = new double[3];
            for (int i = 0; i < 3; i++) {
                pos[i] = raw.getAsJsonArray("StarPos").get(i).getAsDouble();
            }
            positions.remove(address); // most recent last
            positions.put(address, pos);
        } catch (RuntimeException ignored) {
            // not numbers
        }
    }

    private static String text(JsonObject raw, String field) {
        return raw != null && raw.has(field) && raw.get(field).isJsonPrimitive() ? raw.get(field).getAsString() : null;
    }

    private static long number(JsonObject raw, String field) {
        try {
            return raw.has(field) && raw.get(field).isJsonPrimitive() ? raw.get(field).getAsLong() : 0L;
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }
}
