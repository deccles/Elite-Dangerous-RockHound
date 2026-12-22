package org.dce.ed.exec;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;

import com.google.gson.JsonObject;

/**
 * The jump the player's fleet carrier is booked for, when one of the buttons booked it: until the carrier leaves, that
 * button cancels it.
 */
public final class BookedCarrierJump {

    /** What a button is for now. */
    public enum Cancel {
        /** Its script, as always. */
        NO,
        /** Cancelling the jump it booked. */
        POSSIBLE,
        /** The jump it booked can no longer be cancelled. */
        TOO_LATE
    }

    static final String CANCEL_ARGS = "--play cancel-carrier-jump";
    private static final String JUMP_SCRIPTS = "fleet-carrier-jump";
    /** The game says JUMP LOCKED from then on. */
    static final Duration LOCKED = Duration.ofMinutes(10);
    /** A jump booked longer after a button's script began is not that button's. */
    private static final Duration BOOKING_TAKES = Duration.ofMinutes(3);
    private static final Duration CANCELLING_TAKES = Duration.ofMinutes(3);

    private String lastLaunched;
    private Instant launchedAt = Instant.MIN;
    private String bookedBy;
    private Instant departure;
    private Instant cancelLaunchedAt = Instant.MIN;
    private boolean cancelledByButton;

    static boolean books(ExecBinding binding) {
        String script = binding == null ? null : ExecTriggerService.playScriptName(binding.getProgramArgs());
        return script != null && script.startsWith(JUMP_SCRIPTS);
    }

    synchronized void launched(ExecBinding binding, Instant now) {
        if (CANCEL_ARGS.equals(binding.getProgramArgs())) {
            cancelLaunchedAt = now;
        } else if (books(binding)) {
            lastLaunched = binding.getId();
            launchedAt = now;
        }
    }

    /** @param ownCarrier the player's carrier, or 0 when it is not known */
    synchronized void observe(JsonObject event, long ownCarrier, Instant now) {
        String name = text(event, "event");
        if (!"CarrierJumpRequest".equals(name) && !"CarrierJumpCancelled".equals(name)
                || "SquadronCarrier".equals(text(event, "CarrierType"))
                || ownCarrier != 0 && event.has("CarrierID") && event.get("CarrierID").getAsLong() != ownCarrier) {
            return;
        }
        boolean booked = "CarrierJumpRequest".equals(name);
        bookedBy = null;
        departure = null;
        if (booked) {
            cancelledByButton = false;
            Instant leaves = time(text(event, "DepartureTime"));
            if (leaves != null && lastLaunched != null && within(launchedAt, BOOKING_TAKES, now)) {
                bookedBy = lastLaunched;
                departure = leaves;
            }
            lastLaunched = null;
        } else {
            cancelledByButton = within(cancelLaunchedAt, CANCELLING_TAKES, now);
        }
    }

    /** Whether a jump that a button booked has not left yet. */
    synchronized boolean booked(Instant now) {
        return bookedBy != null && now.isBefore(departure);
    }

    synchronized Cancel cancel(String bindingId, Instant now) {
        if (bookedBy == null || !bookedBy.equals(bindingId) || !now.isBefore(departure)) {
            return Cancel.NO;
        }
        return now.isBefore(departure.minus(LOCKED)) ? Cancel.POSSIBLE : Cancel.TOO_LATE;
    }

    /**
     * Whether the cooldown that ends now is the one after a jump was cancelled with its button, asked once: a script
     * waiting for the cooldown would book the same jump again.
     */
    synchronized boolean takeCancelledByButton() {
        boolean was = cancelledByButton;
        cancelledByButton = false;
        return was;
    }

    /** The id of the button that booked the jump, or null; kept with the session. */
    public synchronized String bookedBy() {
        return bookedBy;
    }

    public synchronized void restore(String bindingId, Instant leaves) {
        if (bindingId != null && !bindingId.isBlank() && leaves != null && bookedBy == null) {
            bookedBy = bindingId;
            departure = leaves;
        }
    }

    private static boolean within(Instant from, Duration time, Instant now) {
        return from != Instant.MIN && !now.isAfter(from.plus(time));
    }

    private static String text(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    private static Instant time(String s) {
        try {
            return Instant.parse(s);
        } catch (DateTimeParseException ex) {
            return null;
        }
    }
}
