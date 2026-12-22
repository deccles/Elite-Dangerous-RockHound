package org.dce.ed.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.dce.ed.exec.placeholder.ExecPlaceholderContext;
import org.dce.ed.logreader.EliteEventType;
import org.dce.ed.route.RouteEntry;
import org.dce.ed.route.RouteMarkerKind;
import org.dce.ed.route.RouteSession;
import org.dce.ed.state.SystemState;
import org.junit.jupiter.api.Test;

/** Scripts run one at a time. */
class ScriptQueueTest {

    private final List<String> started = new ArrayList<>();
    private final List<Consumer<String>> ends = new ArrayList<>();
    private final ExecBindingsConfig config = new ExecBindingsConfig();
    private final ExecPlaceholderContext ctx = new ExecPlaceholderContext();
    private final ExecTriggerService service = new ExecTriggerService();
    private String status = "";

    ScriptQueueTest() {
        service.setConfigSupplier(() -> config);
        service.setPlaceholderContext(ctx);
        service.setStatusListener(s -> status = s);
        service.testRunner = (e, ended) -> {
            started.add(e.label());
            ends.add(ended);
        };
    }

    private ExecBinding add(String name, String args) {
        ExecBinding b = new ExecBinding();
        b.setId(name);
        b.setName(name);
        b.setProgramArgs(args);
        b.setEnabled(true);
        config.getBindings().add(b);
        return b;
    }

    private void press(String name) {
        service.runBindingNowById(name);
    }

    private void end(String failure) {
        ends.get(ends.size() - 1).accept(failure);
    }

    @Test
    void theyRunInTheOrderTheyWereAskedFor_alsoAfterAFailure() {
        add("Service", "--play service-ship");
        add("Refuel", "--play refuel");
        add("Unload", "--play unload");
        press("Service");
        press("Refuel");
        press("Unload");
        assertEquals(List.of("Service"), started);
        assertEquals("Running Service… Next: Refuel, Unload", status);
        end("Failed: no focus");
        assertEquals("Failed: no focus | Running Refuel… Next: Unload", status);
        end("");
        end("");
        assertEquals(List.of("Service", "Refuel", "Unload"), started);
        assertEquals("", status);
        assertFalse(service.hasActiveScripts());
    }

    @Test
    void aSecondPress_takesAWaitingScriptOff_andDoesNotRepeatTheRunningOne() {
        add("Service", "--play service-ship");
        add("Refuel", "--play refuel");
        press("Service");
        press("Service");
        assertEquals("Service is already running.", status);
        press("Refuel");
        press("Refuel");
        assertEquals("Refuel no longer waits. Running Service…", status);
        end("");
        assertEquals(List.of("Service"), started);
    }

    @Test
    void anotherChoice_replacesTheOneWaiting() {
        add("Service", "--play service-ship");
        add("Switch", "--play switch-ship $PICK_SHIP");
        press("Service");
        service.runBindingNowById("Switch", "Python");
        service.runBindingNowById("Switch", "Mandalay");
        assertEquals("Running Service… Next: Switch", status);
        List<String> given = new ArrayList<>();
        service.testRunner = (e, ended) -> given.addAll(e.args());
        end("");
        assertEquals(List.of("--play", "switch-ship", "Mandalay"), given);
    }

    @Test
    void evade_stopsTheOthers_andWhatTheyStillSayIsIgnored() {
        add("Autoland", "--play supercruise-to-landing");
        add("Refuel", "--play refuel");
        add("Evade", "--play interdiction-evade");
        press("Autoland");
        press("Refuel");
        press("Evade");
        assertEquals(List.of("Autoland", "Evade"), started);
        assertEquals("Running Evade…", status);
        ends.get(0).accept("Failed: exit 1");
        assertEquals("Running Evade…", status);
        assertTrue(service.hasActiveScripts());
        end("");
        assertEquals(2, started.size());
    }

    @Test
    void killScripts_alsoDropsThoseWaiting() {
        add("Service", "--play service-ship");
        add("Refuel", "--play refuel");
        press("Service");
        press("Refuel");
        service.killRunningScripts();
        end("Failed: exit 1");
        assertEquals(List.of("Service"), started);
        assertFalse(service.hasActiveScripts());
        press("Refuel");
        assertEquals(List.of("Service", "Refuel"), started);
    }

    @Test
    void otherPrograms_doNotWait() {
        add("Service", "--play service-ship");
        add("Notes", "--open");
        press("Service");
        press("Notes");
        assertEquals(List.of("Service", "Notes"), started);
    }

    @Test
    void serviceShip_isSkipped_onceUndocked() {
        SystemState system = new SystemState();
        system.setDocked(true);
        ctx.setSystemStateSupplier(() -> system);
        add("Unload", "--play unload");
        ExecBinding s = add("Service", "--play service-ship");
        s.setTrigger(ExecTriggerId.JOURNAL_EVENT);
        s.setJournalEventType("Docked");
        press("Unload");
        com.google.gson.JsonObject docked = com.google.gson.JsonParser.parseString(
                "{\"timestamp\":\"2026-12-22T00:00:00Z\",\"event\":\"Docked\"}").getAsJsonObject();
        service.onJournalEvent(new org.dce.ed.logreader.EliteLogEvent.GenericEvent(java.time.Instant.now(),
                EliteEventType.DOCKED, docked), null);
        assertEquals("Running Unload… Next: Service", status);
        system.setDocked(false);
        end("");
        assertEquals(List.of("Unload"), started);
        assertEquals("Service skipped: you have undocked", status);
    }

    @Test
    void aJumpThatWaited_neverGoesElsewhereThanWasAsked() {
        RouteSession route = new RouteSession(null, j -> true);
        route.replaceBaseRouteEntries(List.of(RouteEntry.syntheticSystem("Alpha", 1, null, RouteMarkerKind.NONE),
                RouteEntry.syntheticSystem("Beta", 2, null, RouteMarkerKind.NONE),
                RouteEntry.syntheticSystem("Gamma", 3, null, RouteMarkerKind.NONE)));
        route.applyKnownCurrentSystem("Alpha", 1L, null);
        ctx.setFleetRouteSessionSupplier(() -> route);
        add("Unload", "--play unload");
        add("Jump", "--play fleet-carrier-jump $FLEET_CARRIER_DESTINATION $FLEET_CARRIER_BODY");
        press("Unload");
        press("Jump");
        route.applyKnownCurrentSystem("Beta", 2L, null);
        end("");
        assertEquals(List.of("Unload"), started);
        assertEquals("Jump skipped: its destination has changed", status);
    }
}
