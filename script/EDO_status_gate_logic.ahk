#Requires AutoHotkey v2.0

StatusGateAllowsFlightTranslation(statusReadOk, guiFocus, onFoot, docked, gateOnGuiFocus, gateOnFoot) {
    if (gateOnGuiFocus && (!statusReadOk || guiFocus > 0))
        return false
    if (statusReadOk && docked)
        return false
    if (gateOnFoot && statusReadOk && onFoot)
        return false
    return true
}

; Full Spectrum Scanner and Detailed Surface Scanner.
IsScannerGuiFocus(guiFocus) {
    return guiFocus = 9 || guiFocus = 10
}

; True in a scanner and for graceMs after it was last seen: a Y press then must not reach
; Elite as a plain J, which drops out of supercruise.
ScannerSeenRecently(lastScannerTick, nowTick, graceMs) {
    return lastScannerTick > 0 && (nowTick - lastScannerTick) <= graceMs
}

; Elite rewrites Status.json in place, so a read can catch it half-written.
; A failed read keeps the last good status for staleMs instead of blocking
; translation (which would drop a button press in progress).
StatusReadStillOk(lastGoodTick, nowTick, staleMs) {
    if (lastGoodTick <= 0)
        return false
    return (nowTick - lastGoodTick) <= staleMs
}
