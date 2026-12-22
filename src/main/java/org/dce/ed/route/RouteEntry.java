package org.dce.ed.route;

/**
 * One row in the route table (plotted system, synthetic off-route system, or body).
 */
public final class RouteEntry {
    public RouteEntry() {
    }

    public RouteEntry(int i, String systemNameIn, long systemAddressIn, String starClassIn, double dLy,
            RouteScanStatus scanStatusIn) {
        index = i;
        systemName = systemNameIn;
        systemAddress = systemAddressIn;
        starClass = starClassIn;
        distanceLy = dLy;
        status = scanStatusIn;
    }

    public int index;
    public Integer displayIndex;
    public String systemName;
    public long systemAddress;
    public String starClass;
    public boolean isSynthetic;
    public boolean isBodyRow;
    public int indentLevel;
    public RouteMarkerKind markerKind = RouteMarkerKind.NONE;
    public Double x;
    public Double y;
    public Double z;
    /** Per-leg distance (Ly) from the previous entry; null for origin. */
    public Double distanceLy;
    public RouteScanStatus status;
    /** Wall-clock time when a pending status visibly resolved; zero means no active glow. */
    public long statusResolvedAtMillis;

    /** Carrier route: full name of the body to park at here, or null for wherever the game puts it. */
    public String stopBody;
    /** Carrier route: the automatic jump does not go on from here. */
    public boolean stopHold;

    /** {@link #stopBody} without the system's name, or "" without one. */
    public String stopBodyLabel() {
        if (stopBody == null) {
            return "";
        }
        if (stopBody.contains(" / ")) { // planets to look around, and the station to find there
            return stopBody.substring(stopBody.lastIndexOf(" / ") + 3);
        }
        return bodyLabel(systemName, stopBody);
    }

    /** A body's name without that of its system. */
    public static String bodyLabel(String system, String body) {
        String prefix = system + " ";
        return body.regionMatches(true, 0, prefix, 0, prefix.length()) ? body.substring(prefix.length()) : body;
    }

    /**
     * "System > A 4 a". Only the system when the booking names none but a main star, as the game does when no body
     * was chosen.
     */
    public static String withBody(String system, String body) {
        if (system == null || system.isBlank() || body == null || body.isBlank()) {
            return system;
        }
        String label = bodyLabel(system.trim(), body.trim());
        return label.equalsIgnoreCase(system.trim()) || label.matches("[A-Z]") ? system : system.trim() + " > " + label;
    }

    public RouteEntry copy() {
        RouteEntry e = new RouteEntry();
        e.index = index;
        e.displayIndex = displayIndex;
        e.systemName = systemName;
        e.systemAddress = systemAddress;
        e.starClass = starClass;
        e.x = x;
        e.y = y;
        e.z = z;
        e.distanceLy = distanceLy;
        e.status = status;
        e.statusResolvedAtMillis = statusResolvedAtMillis;
        e.isSynthetic = isSynthetic;
        e.isBodyRow = isBodyRow;
        e.indentLevel = indentLevel;
        e.markerKind = markerKind;
        e.stopBody = stopBody;
        e.stopHold = stopHold;
        return e;
    }

    public static RouteEntry syntheticSystem(String name, long address, Double[] coords, RouteMarkerKind markerKind) {
        RouteEntry e = new RouteEntry();
        e.isSynthetic = true;
        e.isBodyRow = false;
        e.systemName = (name != null ? name : "");
        e.systemAddress = address;
        e.starClass = "";
        e.status = RouteScanStatus.PENDING;
        e.markerKind = (markerKind != null ? markerKind : RouteMarkerKind.NONE);
        if (coords != null && coords.length == 3 && coords[0] != null && coords[1] != null && coords[2] != null) {
            e.x = coords[0];
            e.y = coords[1];
            e.z = coords[2];
        }
        return e;
    }

    public static RouteEntry syntheticBody(String bodyName) {
        RouteEntry e = new RouteEntry();
        e.isSynthetic = true;
        e.isBodyRow = true;
        e.systemName = (bodyName != null ? bodyName : "");
        e.systemAddress = 0L;
        e.starClass = "";
        e.status = null;
        e.markerKind = RouteMarkerKind.NONE;
        return e;
    }
}
