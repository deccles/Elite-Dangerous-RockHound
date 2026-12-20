package org.dce.ed.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonParser;

class CarrierFuelEstimatorTest {

    private static final long OWN = 3714348544L;
    private final CarrierFuelEstimator fuel = new CarrierFuelEstimator();

    private void see(String time, String event, String fields) {
        fuel.observe(JsonParser.parseString("{\"timestamp\":\"2026-12-17T" + time + "Z\",\"event\":\"" + event + "\","
                + fields + "}").getAsJsonObject(), OWN);
    }

    private void stats(String time, int level) {
        see(time, "CarrierStats", "\"CarrierID\":" + OWN + ",\"CarrierType\":\"FleetCarrier\",\"FuelLevel\":" + level
                + ",\"SpaceUsage\":{\"TotalCapacity\":25000,\"FreeSpace\":4962}");
    }

    private void location(String time, long id, int system) {
        see(time, "CarrierLocation", "\"CarrierID\":" + id + ",\"CarrierType\":\"FleetCarrier\",\"SystemAddress\":"
                + system);
    }

    private void arrive(String time, int system, double x) {
        see(time, "CarrierJump", "\"MarketID\":" + OWN + ",\"SystemAddress\":" + system + ",\"StarPos\":[" + x
                + ",0,0]");
    }

    @Test
    void notKnown_untilEliteReportsALevel() {
        arrive("10:00:00", 1, 0);
        assertEquals(-1, fuel.needed());
    }

    @Test
    void aJumpBurnsByDistanceLoadAndFuel_andADepositSettlesIt() {
        arrive("10:00:00", 1, 0);
        stats("10:05:00", 1000);
        assertEquals(0, fuel.needed());
        // As recorded: 498.8 ly, 20038 t used, full tank: 120 t.
        location("10:20:00", OWN, 2);
        arrive("10:21:00", 2, 498.8);
        assertEquals(120, fuel.needed());
        // And the next, from 880 t: 119 t more.
        location("10:40:00", OWN, 3);
        arrive("10:41:00", 3, 498.8 + 498.1);
        assertEquals(239, fuel.needed());
        see("10:45:00", "CarrierDepositFuel", "\"CarrierID\":" + OWN + ",\"Amount\":200,\"Total\":961");
        assertEquals(39, fuel.needed());
    }

    @Test
    void unknownDistance_countsAsAFullJump() {
        location("10:00:00", OWN, 1);
        stats("10:05:00", 1000);
        location("10:20:00", OWN, 2);
        assertEquals(120, fuel.needed());
    }

    @Test
    void othersCarriers_andReplayedEvents_changeNothing() {
        arrive("10:00:00", 1, 0);
        stats("10:05:00", 1000);
        location("10:06:00", 999L, 7);
        see("10:07:00", "CarrierDepositFuel", "\"CarrierID\":999,\"Amount\":5,\"Total\":300");
        location("09:00:00", OWN, 8);
        assertEquals(0, fuel.needed());
    }
}
