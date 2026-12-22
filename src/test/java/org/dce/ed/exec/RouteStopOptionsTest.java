package org.dce.ed.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.dce.ed.exec.placeholder.ExecPlaceholderContext;
import org.dce.ed.exec.placeholder.ExecPlaceholderId;
import org.dce.ed.exec.placeholder.ExecPlaceholderResolver;
import org.dce.ed.route.RouteEntry;
import org.dce.ed.route.RouteMarkerKind;
import org.dce.ed.route.RouteSession;
import org.dce.ed.session.FleetCarrierSessionMapper;
import org.dce.ed.state.BodyInfo;
import org.junit.jupiter.api.Test;

import com.google.gson.Gson;

/** What is set on a stop of the carrier's route, and what the jumps do with it. */
class RouteStopOptionsTest {

    private final RouteSession route = new RouteSession(null, j -> true);
    private final ExecPlaceholderContext ctx = new ExecPlaceholderContext();
    private final AtomicReference<String> status = new AtomicReference<>("");

    RouteStopOptionsTest() {
        route.replaceBaseRouteEntries(List.of(stop("Alpha", 1), stop("Beta", 2), stop("Gamma", 3)));
        route.applyKnownCurrentSystem("Alpha", 1L, null);
        ctx.setFleetRouteSessionSupplier(() -> route);
    }

    private static RouteEntry stop(String name, long address) {
        return RouteEntry.syntheticSystem(name, address, null, RouteMarkerKind.NONE);
    }

    private RouteEntry row(int i) {
        return route.getBaseRouteEntries().get(i);
    }

    private String body() {
        return ExecPlaceholderResolver.resolveOne(ctx, null, ExecPlaceholderId.FLEET_CARRIER_BODY);
    }

    @Test
    void eachHop_isGivenItsOwnBody() {
        row(2).stopBody = "Gamma 4 a";
        assertEquals("Unknown", body());
        route.applyKnownCurrentSystem("Beta", 2L, null);
        assertEquals("Gamma 4 a", body());
        route.applyKnownCurrentSystem("Gamma", 3L, null);
        assertEquals("Unknown", body());
    }

    private ExecTriggerService service(String args, int delayMs) {
        ExecBinding binding = new ExecBinding();
        binding.setName("Jump");
        binding.setJarPath("");
        binding.setProgramArgs(args);
        binding.setDelayMs(delayMs);
        binding.setEnabled(true);
        binding.setTrigger(ExecTriggerId.FLEET_COOLDOWN_COMPLETE);
        ExecBindingsConfig config = new ExecBindingsConfig();
        config.getBindings().add(binding);
        ExecTriggerService service = new ExecTriggerService();
        service.setPlaceholderContext(ctx);
        service.setStatusListener(status::set);
        service.setConfigSupplier(() -> config);
        return service;
    }

    @Test
    void theAutomaticJump_waitsAtAHeldStop() {
        ExecTriggerService service = service("--play fleet-carrier-jump $FLEET_CARRIER_DESTINATION", 60_000);
        row(0).stopHold = true;
        service.onFleetCooldownComplete();
        assertFalse(service.hasActiveScripts());
        assertEquals("Holding at Alpha: press Jump to go on.", status.get());

        route.applyKnownCurrentSystem("Beta", 2L, null);
        service.onFleetCooldownComplete();
        assertTrue(service.hasActiveScripts());
        service.killRunningScripts();
    }

    @Test
    void otherScripts_doNotWait() {
        ExecTriggerService service = service("--play fleet-carrier-refuel-simple", 60_000);
        row(0).stopHold = true;
        service.onFleetCooldownComplete();
        assertTrue(service.hasActiveScripts());
        service.killRunningScripts();
    }

    @Test
    void theEndOfTheRoute_isNoHold() {
        row(2).stopHold = true;
        route.applyKnownCurrentSystem("Gamma", 3L, null);
        assertNull(ctx.fleetHeldAt());
    }

    @Test
    void theOptions_areKeptWithTheSession_andWhenRowsMove() {
        row(1).stopBody = "Beta 2";
        row(1).stopHold = true;
        Gson gson = new Gson();
        String json = gson.toJson(FleetCarrierSessionMapper.fromRouteSession(route));
        RouteSession again = new RouteSession(null, j -> true);
        FleetCarrierSessionMapper.applyToRouteSession(again,
                gson.fromJson(json, org.dce.ed.session.FleetCarrierSessionData.class));
        assertEquals("Beta 2", again.getBaseRouteEntries().get(1).stopBody);
        assertTrue(again.getBaseRouteEntries().get(1).stopHold);
        assertFalse(again.getBaseRouteEntries().get(0).stopHold);

        again.moveBaseRouteEntry(1, 3);
        assertEquals("Beta 2", again.getBaseRouteEntries().get(2).stopBody);
    }

    @Test
    void theList_tellsWhatIsSet_andPickingChangesIt() {
        BodyInfo two = new BodyInfo();
        two.setBodyName("Beta 2");
        two.setBodyId(2);
        ExecPicker.Choices c = RouteStopOptions.choices(row(1), true, true, List.of(two),
                SystemStations.Known.NOTHING, false);
        assertEquals(List.of("Hold here until I press Jump", "Park at:"),
                c.first().stream().map(PickItem::label).toList());
        assertEquals("Beta 2", c.items().get(0).value());

        RouteStopOptions.pick(row(1), "Beta 2");
        RouteStopOptions.pick(row(1), RouteStopOptions.HOLD);
        assertEquals("Beta 2", row(1).stopBody);
        c = RouteStopOptions.choices(row(1), true, true, List.of(two),
                SystemStations.Known.NOTHING, false);
        assertEquals(List.of("Don't hold here", "Park anywhere", "Parks at 2, or at:"),
                c.first().stream().map(PickItem::label).toList());

        RouteStopOptions.pick(row(1), RouteStopOptions.ANYWHERE);
        RouteStopOptions.pick(row(1), RouteStopOptions.HOLD);
        assertNull(row(1).stopBody);
        assertFalse(row(1).stopHold);
    }

    @Test
    void theStations_areShownAtTheirBody_orBelowWithoutOne() {
        BodyInfo two = new BodyInfo();
        two.setBodyName("Beta 2");
        two.setBodyId(2);
        SystemStations.Station port = new SystemStations.Station("Hennessy Port", false, "Beta 2");
        SystemStations.Station lost = new SystemStations.Station("Lost Outpost", false, "");
        ExecPicker.Choices c = RouteStopOptions.choices(row(1), true, true, List.of(two),
                new SystemStations.Known(List.of(port, lost), false), false);
        assertEquals(List.of(port), c.items().get(0).stations());
        assertEquals(List.of(lost), c.unplaced());

        RouteEntry atStation = row(1);
        atStation.stopBody = "Beta 2 / Beta 3 / Hennessy Port";
        assertEquals("Hennessy Port", atStation.stopBodyLabel());
    }

    @Test
    void theCountdown_namesTheBody_butNotABareStar() {
        String s = "Nyeajaae AI-V c5-31";
        assertEquals(s + " > A 4 a", RouteEntry.withBody(s, s + " A 4 a"));
        assertEquals(s + " > 2", RouteEntry.withBody(s, s + " 2"));
        assertEquals("Sol > Earth", RouteEntry.withBody("Sol", "Earth"));
        assertEquals(s, RouteEntry.withBody(s, s + " A"));
        assertEquals(s, RouteEntry.withBody(s, s));
        assertEquals(s, RouteEntry.withBody(s, null));
    }
}
