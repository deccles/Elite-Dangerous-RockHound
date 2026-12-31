package org.dce.ed;

/**
 * How the System tab orders body rows and labels the distance column (rocket / star / value toggles).
 */
public enum SystemTabTableSortMode {

    /** Closest to commander first when ship-centric distances are available. */
    FROM_SHIP,

    /** Closest to system entry / primary first ({@code DistanceFromArrivalLS}). */
    FROM_STAR,

    /** Bodies worth money first, then the rest; each group closest to the commander first. */
    BY_VALUE;

    /** Whether this mode orders by distance from the ship, so rows must follow the ship as it moves. */
    public boolean usesShipDistance() {
        return this == FROM_SHIP || this == BY_VALUE;
    }

    public static SystemTabTableSortMode fromPrefsString(String s) {
        if (s == null) {
            return FROM_STAR;
        }
        switch (s.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "ship":
                return FROM_SHIP;
            case "value":
                return BY_VALUE;
            default:
                return FROM_STAR;
        }
    }

    public String toPrefsString() {
        switch (this) {
            case FROM_SHIP:
                return "ship";
            case BY_VALUE:
                return "value";
            default:
                return "star";
        }
    }
}
