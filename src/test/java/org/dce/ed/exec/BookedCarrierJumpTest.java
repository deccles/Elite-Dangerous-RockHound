package org.dce.ed.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;

import javax.swing.JButton;

import org.dce.ed.exec.BookedCarrierJump.Cancel;
import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

class BookedCarrierJumpTest {

    private static final Instant PRESSED = Instant.parse("2026-12-20T16:21:40Z");
    private static final Instant BOOKED = Instant.parse("2026-12-20T16:22:16Z");
    private static final JsonObject REQUEST = json("{\"event\":\"CarrierJumpRequest\",\"CarrierType\":\"FleetCarrier\","
            + "\"CarrierID\":7,\"DepartureTime\":\"2026-12-20T16:38:10Z\"}");
    private static final JsonObject CANCELLED = json("{\"event\":\"CarrierJumpCancelled\","
            + "\"CarrierType\":\"FleetCarrier\",\"CarrierID\":7}");

    private static JsonObject json(String s) {
        return JsonParser.parseString(s).getAsJsonObject();
    }

    private static ExecBinding binding(String name, String args) {
        ExecBinding b = new ExecBinding();
        b.setName(name);
        b.setProgramArgs(args);
        return b;
    }

    private final ExecBinding fetch = binding("Fetch", "--play fleet-carrier-jump $SYSTEM_NAME $PICK_BODY");
    private final ExecBinding jump = binding("Jump", "--play fleet-carrier-jump $FLEET_CARRIER_DESTINATION");
    private final ExecBinding refuel = binding("Refuel", "--play fleet-carrier-refuel-simple");

    private BookedCarrierJump bookedByFetch() {
        BookedCarrierJump b = new BookedCarrierJump();
        b.launched(fetch, PRESSED);
        b.launched(refuel, PRESSED);
        b.observe(REQUEST, 7, BOOKED);
        return b;
    }

    @Test
    void onlyTheButtonThatBookedTheJump_cancelsIt_untilItIsLocked() {
        BookedCarrierJump b = bookedByFetch();
        assertEquals(Cancel.POSSIBLE, b.cancel(fetch.getId(), BOOKED));
        assertEquals(Cancel.NO, b.cancel(jump.getId(), BOOKED));
        assertEquals(Cancel.POSSIBLE, b.cancel(fetch.getId(), Instant.parse("2026-12-20T16:28:09Z")));
        assertEquals(Cancel.TOO_LATE, b.cancel(fetch.getId(), Instant.parse("2026-12-20T16:28:10Z")));
        assertEquals(Cancel.NO, b.cancel(fetch.getId(), Instant.parse("2026-12-20T16:38:10Z")));
        b.observe(CANCELLED, 7, BOOKED.plusSeconds(60));
        assertEquals(Cancel.NO, b.cancel(fetch.getId(), BOOKED.plusSeconds(60)));
    }

    @Test
    void aJumpBookedByHand_orByAnotherCarrier_isNoButtons() {
        BookedCarrierJump b = new BookedCarrierJump();
        b.observe(REQUEST, 7, BOOKED);
        assertNull(b.bookedBy());
        b.launched(fetch, BOOKED.minusSeconds(600));
        b.observe(REQUEST, 7, BOOKED);
        assertNull(b.bookedBy());
        b.launched(fetch, PRESSED);
        b.observe(REQUEST, 8, BOOKED);
        assertNull(b.bookedBy());
        b.observe(REQUEST, 7, BOOKED);
        assertEquals(fetch.getId(), b.bookedBy());
    }

    @Test
    void onlyAfterACancelWithTheButton_theCooldownStartsNothing_once() {
        BookedCarrierJump b = bookedByFetch();
        b.observe(CANCELLED, 7, BOOKED.plusSeconds(60)); // in the game
        assertFalse(b.takeCancelledByButton());

        b = bookedByFetch();
        b.launched(binding("Cancel", BookedCarrierJump.CANCEL_ARGS), BOOKED.plusSeconds(30));
        b.observe(CANCELLED, 7, BOOKED.plusSeconds(50));
        assertTrue(b.takeCancelledByButton());
        assertFalse(b.takeCancelledByButton());

        // Booked anew before that cooldown was asked about: the next one counts again.
        b.observe(CANCELLED, 7, BOOKED.plusSeconds(50));
        b.observe(REQUEST, 7, BOOKED.plusSeconds(120));
        assertFalse(b.takeCancelledByButton());
    }

    @Test
    void aRestart_keepsTheButton() {
        BookedCarrierJump b = new BookedCarrierJump();
        b.restore(null, Instant.parse("2026-12-20T16:38:10Z"));
        assertEquals(Cancel.NO, b.cancel(fetch.getId(), BOOKED));
        b.restore(bookedByFetch().bookedBy(), Instant.parse("2026-12-20T16:38:10Z"));
        assertEquals(Cancel.POSSIBLE, b.cancel(fetch.getId(), BOOKED));
    }

    @Test
    void theButtonSaysCancel_waitsForTheScript_andChangesBack() {
        ExecTriggerService service = new ExecTriggerService();
        JButton button = ExecOverlayButtonSupport.createActionButton(fetch, service, () -> false);
        int usual = button.getPreferredSize().width;
        ExecOverlayButtonSupport.showCancel(button, fetch, Cancel.POSSIBLE, true, false);
        assertEquals("Cancel", button.getText());
        assertNull(button.getIcon());
        assertFalse(button.isEnabled());
        ExecOverlayButtonSupport.showCancel(button, fetch, Cancel.POSSIBLE, false, false);
        assertTrue(button.isEnabled());
        ExecOverlayButtonSupport.showCancel(button, fetch, Cancel.TOO_LATE, false, false);
        assertFalse(button.isEnabled());
        assertTrue(button.getToolTipText().startsWith("Too late"));
        ExecOverlayButtonSupport.showCancel(button, fetch, Cancel.NO, false, false);
        assertEquals("Fetch", button.getText());
        assertTrue(button.getIcon() instanceof ExecPicker.Arrow);
        assertEquals(usual, button.getPreferredSize().width);
    }

    @Test
    void aButtonThatChangedUnderThePointer_isNotPressedByHoveringOn() {
        int[] ran = { 0 };
        JButton button = new JButton("Jump");
        button.addActionListener(e -> ran[0]++);
        ExecOverlayButtonSupport.showCancel(button, jump, Cancel.POSSIBLE, false, true);
        ExecOverlayButtonSupport.hoverClick(button);
        ExecOverlayButtonSupport.showCancel(button, jump, Cancel.POSSIBLE, false, true);
        ExecOverlayButtonSupport.hoverClick(button);
        assertEquals(0, ran[0]);
        ExecOverlayButtonSupport.showCancel(button, jump, Cancel.POSSIBLE, false, false); // the pointer left
        ExecOverlayButtonSupport.hoverClick(button);
        assertEquals(1, ran[0]);
    }

    @Test
    void aJumpScriptWithoutDestination_booksNothing() {
        ExecTriggerService service = new ExecTriggerService();
        service.setPlaceholderContext(new org.dce.ed.exec.placeholder.ExecPlaceholderContext());
        ExecLaunchContext manual = ExecLaunchContext.builder(ExecTriggerId.MANUAL).build();
        assertTrue(service.withoutDestination(jump, manual));
        assertFalse(service.withoutDestination(binding("Sol", "--play fleet-carrier-jump Sol"), manual));
        assertFalse(service.withoutDestination(refuel, manual));
    }

    @Test
    void cancelling_neverRunsTheUsualScript() {
        ExecTriggerService service = new ExecTriggerService();
        JButton button = new JButton("Jump");
        button.addActionListener(e -> { throw new AssertionError("booked again"); });
        ExecOverlayButtonSupport.addPicker(button, jump, service, () -> false);
        service.setConfigSupplier(ExecBindingsConfig::new); // not configured: nothing to launch
        ExecOverlayButtonSupport.showCancel(button, jump, Cancel.POSSIBLE, false, false);
        button.doClick();
        assertFalse(button.isEnabled()); // pressed once
    }
}
