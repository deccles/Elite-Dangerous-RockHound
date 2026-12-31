package org.dce.ed.systemmap.orrery;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.dce.ed.logreader.EliteLogEvent;
import org.dce.ed.logreader.EliteLogParser;
import org.dce.ed.state.BodyInfo;
import org.dce.ed.state.SystemEventProcessor;
import org.dce.ed.state.SystemState;

/** Systems exactly as the game logged them, in the order they were scanned. */
final class RealSystems {

    static final List<String> ALL = List.of("four-stars", "three-stars", "two-stars-many-moons", "far-third-star",
            "one-far-planet");

    private RealSystems() {
    }

    static List<EliteLogEvent> events(String name) throws Exception {
        List<EliteLogEvent> out = new ArrayList<>();
        EliteLogParser parser = new EliteLogParser();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                RealSystems.class.getResourceAsStream("/systemmap/orrery/" + name + ".jsonl"), StandardCharsets.UTF_8))) {
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                out.add(parser.parseRecord(line));
            }
        }
        return out;
    }

    static Map<Integer, BodyInfo> bodies(String name) throws Exception {
        SystemState state = new SystemState();
        SystemEventProcessor processor = new SystemEventProcessor("test", state);
        for (EliteLogEvent e : events(name)) {
            processor.handleEvent(e);
        }
        return state.getBodies();
    }

    static Instant scannedAt(BodyInfo b) {
        return Instant.ofEpochMilli(b.getOrbitalEpochMillis().longValue());
    }
}
