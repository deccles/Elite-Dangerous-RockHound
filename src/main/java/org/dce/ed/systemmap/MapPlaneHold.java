package org.dce.ed.systemmap;

/**
 * The pair of world axes the map is already drawn on, so more scans do not turn the whole picture on its side.
 *
 * @param always keep these axes even if the system turns out to be flat along one of them; when false they are kept
 *               only while they still show the system's spread
 */
public record MapPlaneHold(int axis0, int axis1, boolean always) {
}
