package org.dce.ed.route;

import java.util.List;

/**
 * Assigns {@link RouteMarkerKind} for current system, side-trip target, and pending jump.
 * {@code chargingActive} replaces reading a live Swing timer (e.g. pass {@code jumpFlashTimer.isRunning()} from UI).
 */
public final class RouteMarkerAssignment {

    private RouteMarkerAssignment() {
    }

    public static void applyMarkerKinds(List<RouteEntry> entries,
            String currentName,
            long currentSystemAddress,
            int currentBaseIndex,
            String targetSystemName,
            long targetSystemAddress,
            Long destinationSystemAddress,
            Integer destinationBodyId,
            String destinationName,
            String pendingJumpLockedName,
            long pendingJumpLockedAddress,
            boolean chargingActive) {
        applyMarkerKinds(entries,
                currentName,
                currentSystemAddress,
                currentBaseIndex,
                targetSystemName,
                targetSystemAddress,
                destinationSystemAddress,
                destinationBodyId,
                destinationName,
                pendingJumpLockedName,
                pendingJumpLockedAddress,
                chargingActive,
                false);
    }

    public static void applyMarkerKinds(List<RouteEntry> entries,
            String currentName,
            long currentSystemAddress,
            int currentBaseIndex,
            String targetSystemName,
            long targetSystemAddress,
            Long destinationSystemAddress,
            Integer destinationBodyId,
            String destinationName,
            String pendingJumpLockedName,
            long pendingJumpLockedAddress,
            boolean chargingActive,
            boolean loopWrapTarget) {
        if (entries == null) {
            return;
        }

        for (RouteEntry e : entries) {
            if (e == null) {
                continue;
            }
            if (e.isBodyRow) {
                continue;
            }
            e.markerKind = RouteMarkerKind.NONE;
        }

        int currentRow = -1;
        // An off-base custom-route intermediate cannot advance currentBaseIndex. Prefer its
        // synthetic row when it matches the live system.
        for (int i = 0; i < entries.size(); i++) {
            RouteEntry e = entries.get(i);
            if (e == null || e.isBodyRow || !e.isSynthetic) {
                continue;
            }
            if (RouteGeometry.rowMatchesSystem(e, currentName, currentSystemAddress)) {
                currentRow = i;
                break;
            }
        }

        // Prefer the base-route hop tagged with currentBaseIndex (survives deepCopy via entry.index).
        // Trust the index even when session name briefly disagrees — reconcile owns fixing the cursor.
        if (currentRow < 0) {
            for (int i = 0; i < entries.size(); i++) {
                RouteEntry e = entries.get(i);
                if (e == null || e.isBodyRow || e.isSynthetic) {
                    continue;
                }
                if (e.index == currentBaseIndex) {
                    currentRow = i;
                    break;
                }
            }
        }
        if (currentRow < 0) {
            currentRow = RouteGeometry.findSystemRowFrom(
                    entries, currentName, currentSystemAddress, Math.max(0, currentBaseIndex));
        }
        if (currentRow < 0) {
            currentRow = RouteGeometry.findSystemRow(entries, currentName, currentSystemAddress);
        }
        if (currentRow >= 0) {
            RouteEntry cur = entries.get(currentRow);
            if (cur != null && !cur.isBodyRow) {
                cur.markerKind = RouteMarkerKind.CURRENT;
            }
        }

        RouteEntry nextHop = null;
        if (currentRow >= 0) {
            for (int i = currentRow + 1; i < entries.size(); i++) {
                RouteEntry e = entries.get(i);
                if (e == null) {
                    continue;
                }
                if (e.isBodyRow) {
                    continue;
                }
                if (e.isSynthetic) {
                    continue;
                }
                nextHop = e;
                break;
            }
        }

        boolean hasSideTripTarget = (targetSystemName != null && !targetSystemName.isBlank());

        RouteEntry pending = null;

        if (!hasSideTripTarget) {
            if (chargingActive && destinationBodyId == null) {
                String destNameForPending = pendingJumpLockedName;
                long destAddrForPending = pendingJumpLockedAddress;

                if (destNameForPending == null || destNameForPending.isBlank()) {
                    destNameForPending = destinationName;
                }
                if (destAddrForPending == 0L && destinationSystemAddress != null) {
                    destAddrForPending = destinationSystemAddress.longValue();
                }

                if (destAddrForPending != 0L || (destNameForPending != null && !destNameForPending.isBlank())) {
                    int from = Math.max(0, currentRow);
                    int destRow = RouteGeometry.findSystemRowFrom(
                            entries, destNameForPending, destAddrForPending, from);
                    if (destRow < 0) {
                        destRow = RouteGeometry.findSystemRowFrom(
                                entries, destNameForPending, destAddrForPending, currentBaseIndex);
                    }
                    if (destRow >= 0 && destRow != currentRow) {
                        RouteEntry e = entries.get(destRow);
                        if (e != null && !e.isBodyRow) {
                            pending = e;
                        }
                    }
                }
            }

            if (pending == null && nextHop != null) {
                // Keep next-system PENDING even when Status targets a local station/body.
                // Local destination is shown as an indented body row; suppressing the next hop
                // made Set Next Destination / markers look stuck on the current system.
                pending = nextHop;
            }

            if (pending != null) {
                pending.markerKind = RouteMarkerKind.PENDING_JUMP;
            }
        }

        if (hasSideTripTarget) {
            // Prefer the occurrence at/after CURRENT so looped custom routes do not put the
            // next-stop TARGET on an earlier duplicate, except for the explicit end-to-start wrap.
            int targetStart = loopWrapTarget ? 0 : (currentRow >= 0 ? currentRow + 1 : 0);
            int targetEnd = loopWrapTarget && currentRow >= 0 ? currentRow : entries.size();
            RouteEntry target = firstTarget(entries, targetStart, targetEnd, targetSystemName, targetSystemAddress);
            if (target == null) {
                // Only behind CURRENT: the commander is going back to a system already passed.
                target = firstTarget(entries, 0, targetStart, targetSystemName, targetSystemAddress);
            }
            if (target != null && target.markerKind == RouteMarkerKind.NONE) {
                target.markerKind = chargingActive ? RouteMarkerKind.PENDING_JUMP : RouteMarkerKind.TARGET;
            }
        }
    }

    private static RouteEntry firstTarget(List<RouteEntry> entries, int from, int to,
            String targetSystemName, long targetSystemAddress) {
        for (int i = from; i < to; i++) {
            if (matchesTarget(entries.get(i), targetSystemName, targetSystemAddress)) {
                return entries.get(i);
            }
        }
        return null;
    }

    private static boolean matchesTarget(RouteEntry e, String targetSystemName, long targetSystemAddress) {
        if (e == null) {
            return false;
        }
        if (e.isBodyRow) {
            return false;
        }

        if (targetSystemAddress != 0L && e.systemAddress != 0L) {
            if (e.systemAddress == targetSystemAddress) {
                return true;
            }
        }

        if (targetSystemName != null && !targetSystemName.isBlank() && e.systemName != null) {
            if (targetSystemName.equals(e.systemName)) {
                return true;
            }
        }

        return false;
    }
}
