package org.dce.ed;

import java.util.Locale;
import java.util.Map;

/**
 * Landing pad size each ship needs, keyed by journal ship id ({@code Loadout.Ship}).
 * Pad sizes use Ardent's {@code maxLandingPadSize} scale: 1 small, 2 medium, 3 large.
 */
public final class ShipPadSize {

    public static final int UNKNOWN = 0;
    public static final int SMALL = 1;
    public static final int MEDIUM = 2;
    public static final int LARGE = 3;

    private static final Map<String, Integer> BY_SHIP = Map.ofEntries(
            Map.entry("sidewinder", SMALL),
            Map.entry("eagle", SMALL),
            Map.entry("hauler", SMALL),
            Map.entry("adder", SMALL),
            Map.entry("viper", SMALL),
            Map.entry("viper_mkiii", SMALL),
            Map.entry("viper_mkiv", SMALL),
            Map.entry("cobramkiii", SMALL),
            Map.entry("cobramkiv", SMALL),
            Map.entry("cobramkv", SMALL),
            Map.entry("dolphin", SMALL),
            Map.entry("vulture", SMALL),
            Map.entry("diamondback", SMALL),
            Map.entry("diamondbackxl", SMALL),
            Map.entry("empire_courier", SMALL),
            Map.entry("empire_eagle", SMALL),
            Map.entry("smallcombat01_nx", SMALL),
            Map.entry("type6", MEDIUM),
            Map.entry("asp", MEDIUM),
            Map.entry("asp_scout", MEDIUM),
            Map.entry("federation_dropship", MEDIUM),
            Map.entry("federation_dropship_mkii", MEDIUM),
            Map.entry("federation_gunship", MEDIUM),
            Map.entry("ferdelance", MEDIUM),
            Map.entry("independant_trader", MEDIUM),
            Map.entry("krait_mkii", MEDIUM),
            Map.entry("krait_light", MEDIUM),
            Map.entry("mamba", MEDIUM),
            Map.entry("python", MEDIUM),
            Map.entry("python_nx", MEDIUM),
            Map.entry("typex", MEDIUM),
            Map.entry("typex_2", MEDIUM),
            Map.entry("typex_3", MEDIUM),
            Map.entry("type8", MEDIUM),
            Map.entry("mandalay", MEDIUM),
            Map.entry("corsair", MEDIUM),
            Map.entry("lakonminer", MEDIUM),
            Map.entry("mediumtransport01", MEDIUM),
            Map.entry("type7", LARGE),
            Map.entry("type9", LARGE),
            Map.entry("type9_military", LARGE),
            Map.entry("anaconda", LARGE),
            Map.entry("federation_corvette", LARGE),
            Map.entry("cutter", LARGE),
            Map.entry("belugaliner", LARGE),
            Map.entry("empire_trader", LARGE),
            Map.entry("orca", LARGE),
            Map.entry("panthermkii", LARGE),
            Map.entry("explorer_nx", LARGE));

    private ShipPadSize() {
    }

    /** Pad size the ship needs, or {@link #UNKNOWN}. */
    public static int forShip(String shipType) {
        if (shipType == null || shipType.isBlank()) {
            return UNKNOWN;
        }
        return BY_SHIP.getOrDefault(shipType.trim().toLowerCase(Locale.ROOT), UNKNOWN);
    }

    public static String label(int padSize) {
        return switch (padSize) {
            case SMALL -> "Small";
            case MEDIUM -> "Medium";
            case LARGE -> "Large";
            default -> "Unknown";
        };
    }
}
