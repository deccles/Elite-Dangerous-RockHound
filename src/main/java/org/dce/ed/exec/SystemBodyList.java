package org.dce.ed.exec;

import java.util.Collection;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

import javax.swing.JButton;
import javax.swing.SwingUtilities;

import org.dce.ed.exec.SystemStations.Station;
import org.dce.ed.state.BodyInfo;

/** The bodies of a system with their stations, for every list that one is picked from. */
final class SystemBodyList {

    private SystemBodyList() {
    }

    /** The stations known now, those seen in orbit marked so. */
    static SystemStations.Known stations(ExecTriggerService service, String system, long address) {
        if (service == null || system == null) {
            return SystemStations.Known.NOTHING;
        }
        SystemStations.Known known = service.systemStations().known(system);
        return new SystemStations.Known(service.stationSignals().corrected(address, known.stations()),
                known.failed());
    }

    /** @param first the rows above the bodies, made from the bodies' own rows */
    static ExecPicker.Choices of(String system, Collection<BodyInfo> bodies, SystemStations.Known known,
            Function<List<PickItem>, List<PickItem>> first, String whenEmpty) {
        List<Station> placed = BodyPickList.place(system, bodies, known.stations());
        List<PickItem> rows = BodyPickList.of(system, bodies, placed);
        return new ExecPicker.Choices(first.apply(rows), rows, whenEmpty, BodyPickList.unplaced(rows, placed),
                known.failed());
    }

    /** The list opens with the stations known already; any others are added to it when EDSM answers. */
    static void askForStations(ExecTriggerService service, String system, JButton anchor,
            Supplier<ExecPicker.Choices> choices) {
        if (service != null && system != null) {
            service.systemStations().refresh(system,
                    () -> SwingUtilities.invokeLater(() -> ExecPicker.update(anchor, choices)));
        }
    }
}
