package org.dce.ed.exobiology;

import java.util.function.LongConsumer;

import org.dce.ed.logreader.event.StatusEvent;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * When the commander last drew the Genetic Sampler on foot (anywhere) and kept it out long enough for the
 * animation to finish ({@link ScanAnimationGuard#finishedDraw}). Drawing it replays the scanner animation that a
 * too-quick board skipped, so every unconfirmed completion flagged before that draw is resolved.
 * <p>
 * Global, not per body or system, so a flag left in a system the commander has since left still clears.
 * The overlay installs persistence at startup; tests leave it off so they never touch live preferences.
 */
public final class BioScannerDrawn {

    private static volatile long lastDrawnEpochMs = Long.MIN_VALUE;
    private static volatile LongConsumer persistence;

    private BioScannerDrawn() {
    }

    /** Restores the last drawn time and saves future ones (overlay startup only). */
    public static void installPersistence(long restoredEpochMs, LongConsumer save) {
        if (restoredEpochMs > lastDrawnEpochMs) {
            lastDrawnEpochMs = restoredEpochMs;
        }
        persistence = save;
    }

    public static long lastDrawnEpochMs() {
        return lastDrawnEpochMs;
    }

    /** @return true when this moves the drawn time forward */
    public static boolean markDrawn(long epochMs) {
        if (epochMs <= lastDrawnEpochMs) {
            return false;
        }
        lastDrawnEpochMs = epochMs;
        LongConsumer save = persistence;
        if (save != null) {
            try {
                save.accept(epochMs);
            } catch (Exception ignored) {
                // best-effort
            }
        }
        return true;
    }

    /** Status.json on foot with the Genetic Sampler selected. */
    public static boolean isSamplerDrawn(StatusEvent status) {
        if (status == null || !status.isOnFoot()) {
            return false;
        }
        return isSamplerWeapon(stringField(status.getRawJson(), "SelectedWeapon"))
                || isSamplerWeapon(stringField(status.getRawJson(), "SelectedWeapon_Localised"));
    }

    static boolean isSamplerWeapon(String weapon) {
        if (weapon == null) {
            return false;
        }
        String w = weapon.toLowerCase(java.util.Locale.ROOT);
        return w.contains("sampletool") || w.contains("genetic sampler");
    }

    private static String stringField(JsonObject obj, String key) {
        if (obj == null) {
            return null;
        }
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull()) {
            return null;
        }
        try {
            return el.getAsString();
        } catch (Exception e) {
            return null;
        }
    }

    /** Tests only. */
    public static void resetForTests() {
        lastDrawnEpochMs = Long.MIN_VALUE;
        persistence = null;
    }
}
