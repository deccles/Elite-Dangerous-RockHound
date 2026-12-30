#Requires AutoHotkey v2.0
#SingleInstance Force
#Include EDO_fss_chord_logic.ahk
#Include EDO_b_chord_logic.ahk
#Include EDO_status_gate_logic.ahk
#Include EDO_xinput_buttons.ahk
#UseHook
A_HotkeyInterval := 2000
A_MaxHotkeysPerInterval := 20000
OnError(SuppressAhkErrorDialog)

SuppressAhkErrorDialog(*) {
    return 1
}
; ============================================================
; Elite Dangerous throttle translator (AHK v2)
; - Reads Status.json: GuiFocus + OnFoot + Docked
; - Translation ON only when: Elite active, GuiFocus==0, OnFoot==false, not docked, no modifier keys held
; - Flydigi keyboard mappings (no joystick/POV polling — that crashed AHK):
;     F9 -> Ctrl+Alt+W (hold)
;     F7 -> Ctrl+Alt+S (hold)
;     Y  -> J (hotkey; delayed until release so Y+RB can enter FSS without FSD)
;     B  -> Ctrl+Alt+B boost on release (XInput, not DirectInput 1Joy)
;     Y+D-pad left/right -> Galaxy/System Map (XInput D-pad; consumes Y so release does not FSD)
; - 25% snap + long press:
;     PgUp tap -> +25%, hold -> 100%
;     PgDn tap -> -25%, hold -> 0%
;     Uses Ctrl+Alt+Numpad presets (safe try/finally)
; - Visual indicators:
;     Tooltip #1: XLT, Status, In (drive + PgUp/PgDn), Out (current CA chord), Last (preset/GUI pulse)
;     Tooltip #3: CA+W or CA+S when script is injecting throttle chord
; ============================================================

; -------------------------
; Window detection
; -------------------------
isEliteActive() {
    return WinActive("ahk_exe EliteDangerous64.exe")
        || WinActive("ahk_exe EliteDangerousOdyssey64.exe")
        || WinActive("ahk_exe EliteDangerous.exe")
        || WinActive("ahk_exe EliteDangerous32.exe")
}

; -------------------------
; Config
; -------------------------
global tickMs := 20
global pollMs := 10
global longPressMs := 350

; CALIBRATION:
; Time (ms) holding throttle-up from 0% -> 100% in Elite (tweak once)
global timeToFullMs := 1600

; Extra keyboard modifiers (held => translation OFF)
global modifierButtons := []

; Flydigi maps LB/RB to these keys.
global driveDownButton := "F7" ; -> Ctrl+Alt+S (flight), q/e tap in GUI
global driveUpButton   := "F9" ; -> Ctrl+Alt+W (flight), q/e tap in GUI
global fssChordState := FssChordLogic()
global bChordState := BChordLogic()
global bPrev := false
global xinputButtonsPrev := 0
global yHotkeyHeld := false
; Y (J) went down while the scanners block it, and has not been released since.
global jHeldFromScanner := false
global lastScannerTick := 0
global scannerGraceMs := 1000
global guiDriveDownKey := "q"
global guiDriveUpKey   := "e"
global guiTapMs := 35
global guiDebounceMs := 150

; Keys used for chord base (bind these in ELITE ship throttle to Ctrl+Alt+W / Ctrl+Alt+S)
global throttleUpBaseKey := "w"
global throttleDownBaseKey := "s"

; Status.json gating
global statusJsonPath := EnvGet("USERPROFILE") "\Saved Games\Frontier Developments\Elite Dangerous\Status.json"
global gateOnGuiFocus := true
global gateOnFoot := true

; GUI-assume cooldown (optional extra keys that briefly force translation OFF)
global guiAssumeJoyButtons := []
global guiAssumeMs := 900
global guiAssumeUntilTick := 0

; -------------------------
; Indicators
; -------------------------
global showXltIndicator := false
global xltTipId := 1
global xltTipX := A_ScreenWidth - 200
global xltTipY := 10

global showEmitIndicator := false
global emitTipId := 3
global emitTipX := A_ScreenWidth - 200
global emitTipY := 30

; -------------------------
; Internal state
; -------------------------
global throttlePct := 0.0          ; 0..100 estimated continuous throttle
global wDown := false
global sDown := false
global wsLastTick := 0

; Script injection flags (used for indicator)
global sentW := false
global sentS := false

; Last one-shot emit (preset numpad / GUI tap) for tooltip
global lastPulseEmitLabel := ""
global lastPulseEmitTick := 0
global pulseEmitShowMs := 3500

; Shared chord modifier hold counter (prevents Ctrl/Alt leaking or popping early)
global chordHoldCount := 0

global injectedCtrlAlt := false
; Status.json fields
global lastGuiFocus := -1
global lastOnFoot := false
global lastDocked := false
global statusReadOk := false
global statusLastGoodTick := 0
global statusStaleMs := 500
global guiDriveUpSent := false
global guiDriveDownSent := false
global lastGuiDriveTick := 0

; Joy edge tracking
global joyPrev := Map()

; Step-key tracking
global stepKeyDown := Map()
global stepKeyLongFired := Map()
global stepTimerKey := ""

; Output queue
global actionQueue := []
global queueRunning := false

; Elite active transition tracking (prevents key-up spam outside the game)
global eliteActivePrev := false

; Paste de-bounce (prevents double/triple paste in Elite UI fields)
global pasteDebounceMs := 250
global lastPasteTick := 0

ensureEliteActiveContext() {
    global eliteActivePrev, joyPrev
    global xltTipId, emitTipId

    active := isEliteActive()

    if (!active) {
        ; If we just left Elite, do one safety release.
        if (eliteActivePrev) {
            hardReleaseWS()
            joyPrev.Clear()
            try {
                ToolTip(,,, xltTipId)
                ToolTip(,,, emitTipId)
                ToolTip(,,, 2)
            } catch {
            }
        }

        eliteActivePrev := false
        return false
    }

    eliteActivePrev := true
    return true
}


; -------------------------
; Exit safety: never leave modifiers “down”
; -------------------------
OnExit(ReleaseAllKeys)

ReleaseAllKeys(*) {
    global chordHoldCount, injectedCtrlAlt
    try {
        ToolTip(,,, xltTipId)
        ToolTip(,,, emitTipId)
        ToolTip(,,, 2)
    } catch {
    }

    chordHoldCount := 0
    SendEvent "{" throttleUpBaseKey " up}{" throttleDownBaseKey " up}"

    if (injectedCtrlAlt) {
        if (!GetKeyState("Alt", "P"))
            SendEvent "{Alt up}"
        if (!GetKeyState("Ctrl", "P"))
            SendEvent "{Ctrl up}"
        injectedCtrlAlt := false
    }

    if (!GetKeyState("Shift", "P"))
        SendEvent "{Shift up}"
    if (!GetKeyState("LWin", "P"))
        SendEvent "{LWin up}"
    if (!GetKeyState("RWin", "P"))
        SendEvent "{RWin up}"

}

; -------------------------
; Gating helpers
; -------------------------
modifierHeld() {
    global modifierButtons
    for btn in modifierButtons {
        if (GetKeyState(btn, "P"))
            return true
    }
    return false
}

; True if throttle/drive key is held. GetAsyncKeyState(VK) matches Flydigi's
; synthetic F-keys more reliably than GetKeyState("F7").
driveKeyPhysDown(keyName) {
    if RegExMatch(keyName, "i)^F(\d{1,2})$", &m) {
        n := Integer(m[1])
        if (n >= 1 && n <= 24) {
            vk := 0x70 + (n - 1)
            return (DllCall("user32\GetAsyncKeyState", "int", vk, "short") & 0x8000) != 0
        }
    }
    return GetKeyState(keyName, "P")
}

vkAsyncDown(vk) {
    return (DllCall("user32\GetAsyncKeyState", "int", vk, "short") & 0x8000) != 0
}

notePulseEmit(label) {
    global lastPulseEmitLabel, lastPulseEmitTick
    lastPulseEmitLabel := label
    lastPulseEmitTick := A_TickCount
}

isGuiAssumed() {
    global guiAssumeUntilTick
    return A_TickCount < guiAssumeUntilTick
}

translationAllowed() {
    global gateOnGuiFocus, gateOnFoot, statusReadOk, lastGuiFocus, lastOnFoot, lastDocked

    if (!isEliteActive())
        return false

    if (A_IsSuspended)
        return false

    ; If user is holding keyboard modifiers (copy/paste, alt-tab, etc), don't inject anything.
    if (GetKeyState("Ctrl", "P")
        || GetKeyState("Alt", "P")
        || GetKeyState("Shift", "P")
        || GetKeyState("LWin", "P")
        || GetKeyState("RWin", "P")) {
        return false
    }

    if (modifierHeld())
        return false

    if (isGuiAssumed())
        return false

    if (!StatusGateAllowsFlightTranslation(statusReadOk, lastGuiFocus, lastOnFoot, lastDocked, gateOnGuiFocus, gateOnFoot))
        return false

    return true
}

; Short label for the XLT tooltip when translation is blocked (keep in sync with translationAllowed).
translationBlockReason() {
    global gateOnGuiFocus, gateOnFoot, statusReadOk, lastGuiFocus, lastOnFoot, lastDocked

    if (!isEliteActive())
        return "not Elite active"
    if (A_IsSuspended)
        return "AHK suspended"
    if (GetKeyState("Ctrl", "P") || GetKeyState("Alt", "P") || GetKeyState("Shift", "P")
        || GetKeyState("LWin", "P") || GetKeyState("RWin", "P"))
        return "Ctrl/Alt/Shift/Win held"
    if (modifierHeld())
        return "modifierButtons held"
    if (isGuiAssumed())
        return "GUI-assume cooldown"
    if (gateOnGuiFocus) {
        if (!statusReadOk)
            return "Status.json unreadable"
        if (lastGuiFocus > 0)
            return "GuiFocus>0 (menus)"
    }
    if (statusReadOk && lastDocked)
        return "docked"
    if (gateOnFoot && statusReadOk && lastOnFoot)
        return "on foot"
    return ""
}

scannerBlocksJ() {
    global lastScannerTick, scannerGraceMs
    return isEliteActive() && !A_IsSuspended
        && ScannerSeenRecently(lastScannerTick, A_TickCount, scannerGraceMs)
}

isEliteGuiFocusActive() {
    global gateOnGuiFocus, statusReadOk, lastGuiFocus
    if (!isEliteActive())
        return false
    return gateOnGuiFocus && statusReadOk && (lastGuiFocus > 0)
}

sendGuiDriveDown(which) {
    global guiDriveUpKey, guiDriveDownKey, guiTapMs, guiDebounceMs, lastGuiDriveTick
    if (A_TickCount - lastGuiDriveTick < guiDebounceMs)
        return
    lastGuiDriveTick := A_TickCount

    if (which = "up") {
        notePulseEmit("tap {" guiDriveUpKey "} (GUI panel)")
        SendEvent "{" guiDriveUpKey " down}"
        Sleep guiTapMs
        SendEvent "{" guiDriveUpKey " up}"
    } else {
        notePulseEmit("tap {" guiDriveDownKey "} (GUI panel)")
        SendEvent "{" guiDriveDownKey " down}"
        Sleep guiTapMs
        SendEvent "{" guiDriveDownKey " up}"
    }
}

sendGuiDriveUp(which) {
    ; No-op: GUI drive keys are tapped on button-down.
}

; -------------------------
; Paste handling (Elite UI fields)
; -------------------------
elitePasteOnce() {
    global pasteDebounceMs, lastPasteTick
    global gateOnGuiFocus, statusReadOk, lastGuiFocus

    ; Debounce: ignore rapid repeats (key repeat / double trigger)
    if (A_TickCount - lastPasteTick < pasteDebounceMs)
        return
    lastPasteTick := A_TickCount

    ; In Elite UI screens (GalaxyMap/SystemMap/Station menus) the normal Ctrl+V sometimes double/triple fires.
    ; When GuiFocus>0 (or Status.json is not readable), inject the clipboard text directly once.
    if (gateOnGuiFocus && (!statusReadOk || lastGuiFocus > 0)) {
        t := A_Clipboard
        if (t != "")
            SendText(t)
        else
            Send "^v"
        return
    }

    ; Otherwise, do the normal paste
    Send "^v"
}

; -------------------------
; Chord send helpers (Ctrl+Alt held safely)
; -------------------------
chordModsDown() {
    global chordHoldCount, injectedCtrlAlt
    chordHoldCount += 1
    if (chordHoldCount = 1) {
        injectedCtrlAlt := true
        SendEvent "{Ctrl down}"
        Sleep 2
        SendEvent "{Alt down}"
    }
}

chordModsUp() {
    global chordHoldCount, injectedCtrlAlt

    if (chordHoldCount <= 0) {
        chordHoldCount := 0
        injectedCtrlAlt := false
        if (!GetKeyState("Alt", "P"))
            SendEvent "{Alt up}"
        if (!GetKeyState("Ctrl", "P"))
            SendEvent "{Ctrl up}"
        return
    }

    chordHoldCount -= 1
    if (chordHoldCount = 0) {
        if (!GetKeyState("Alt", "P"))
            SendEvent "{Alt up}"
        Sleep 2
        if (!GetKeyState("Ctrl", "P"))
            SendEvent "{Ctrl up}"
        injectedCtrlAlt := false
    }
}

sendThrottleChordDown(baseKey) {
    chordModsDown()
    Sleep 2
    SendEvent "{" baseKey " down}"
}

sendThrottleChordUp(baseKey) {
    SendEvent "{" baseKey " up}"
    Sleep 2
    chordModsUp()
}

; -------------------------
; Hard release (kills any chance of stuck injected keys)
; -------------------------
hardReleaseWS() {
    global sentW, sentS, wDown, sDown, wsLastTick
    global throttleUpBaseKey, throttleDownBaseKey, chordHoldCount, injectedCtrlAlt
    global fssChordState, bChordState, bPrev, xinputButtonsPrev, yHotkeyHeld

    ; Only release chords that this script believes it has pressed,
    ; to avoid cancelling the user's own W/S key holds.
    if (sentW)
        sendThrottleChordUp(throttleUpBaseKey)
    if (sentS)
        sendThrottleChordUp(throttleDownBaseKey)

    sentW := false
    sentS := false
    wDown := false
    sDown := false
    wsLastTick := 0
    chordHoldCount := 0
    fssChordState.Reset()
    bChordState.Reset()
    bPrev := false
    xinputButtonsPrev := 0
    yHotkeyHeld := false

    if (injectedCtrlAlt) {
        if (!GetKeyState("Alt", "P"))
            SendEvent "{Alt up}"
        if (!GetKeyState("Ctrl", "P"))
            SendEvent "{Ctrl up}"
        injectedCtrlAlt := false
    }

    SetTimer(wsTick, 0)
}

handleFlightYDown() {
    global fssChordState
    fssChordState.Handle("Y_DOWN")
}

handleFlightYUp() {
    global fssChordState, lastScannerTick, scannerGraceMs
    if (fssChordState.Handle("Y_UP") = "FSD") {
        if (ScannerSeenRecently(lastScannerTick, A_TickCount, scannerGraceMs)) {
            notePulseEmit("FSD (Y) ignored: just left a scanner")
            return
        }
        SendEvent "{j}"
        notePulseEmit("FSD (Y)")
    }
}

handleFlightRbDown() {
    global fssChordState
    action := fssChordState.Handle("RB_DOWN")
    if (action = "FSS") {
        SendEvent "{vkC0}"
        notePulseEmit("FSS (Y+RB)")
    } else if (action = "THROTTLE_UP_DOWN") {
        handleWDown()
    }
}

handleFlightRbUp() {
    global fssChordState
    if (fssChordState.Handle("RB_UP") = "THROTTLE_UP_UP")
        handleWUp()
}

sendCtrlAltKeyTap(keyName, label) {
    notePulseEmit(label)
    chordModsDown()
    try {
        Sleep 2
        SendEvent "{" keyName " down}"
        Sleep 35
        SendEvent "{" keyName " up}"
    } finally {
        chordModsUp()
    }
}

handleFlightDpad(direction) {
    global fssChordState
    eventName := direction = "left" ? "DPAD_LEFT"
        : direction = "right" ? "DPAD_RIGHT"
        : direction = "up" ? "DPAD_UP"
        : "DPAD_DOWN"
    action := fssChordState.Handle(eventName)
    switch action {
        case "PIP_SYSTEMS":
            sendCtrlAltKeyTap("Left", "Systems pip (D-pad Left)")
        case "PIP_WEAPONS":
            sendCtrlAltKeyTap("Right", "Weapons pip (D-pad Right)")
        case "GALAXY_MAP":
            sendCtrlAltKeyTap("Numpad6", "Galaxy Map (Y+Left)")
        case "SYSTEM_MAP":
            sendCtrlAltKeyTap("Numpad8", "System Map (Y+Right)")
        case "PIP_ENGINES":
            sendCtrlAltKeyTap("Up", "Engines pip (D-pad Up)")
        case "COCKPIT_MODE":
            notePulseEmit("Cockpit mode (Y+Up)")
            SendEvent "{m}"
        case "RESET_PIPS":
            sendCtrlAltKeyTap("Down", "Balance power (D-pad Down)")
        case "TARGET_ROUTE":
            sendCtrlAltKeyTap("Numpad0", "Next route system (Y+Down)")
    }
}

; -------------------------
; Ctrl+Alt+Numpad speed helpers (SAFE: always releases)
; -------------------------
sendCtrlAltNumpad(numKeyName, holdMs := 35) {
    notePulseEmit("Ctrl+Alt+" numKeyName " (preset)")
    try {
        SendEvent "{Ctrl down}"
        Sleep 5
        SendEvent "{Alt down}"
        Sleep 5

        SendEvent "{" numKeyName " down}"
        Sleep holdMs
        SendEvent "{" numKeyName " up}"
    } finally {
        Sleep 5
        SendEvent "{Alt up}"
        Sleep 5
        SendEvent "{Ctrl up}"
    }
}

sendSetSpeedPercent(pct) {
    if (pct <= 0)
        sendCtrlAltNumpad("Numpad1", 40)
    else if (pct = 25)
        sendCtrlAltNumpad("Numpad2", 40)
    else if (pct = 50)
        sendCtrlAltNumpad("Numpad3", 40)
    else if (pct = 75)
        sendCtrlAltNumpad("Numpad4", 40)
    else
        sendCtrlAltNumpad("Numpad5", 40)
}

; -------------------------
; Queue
; -------------------------
enqueueAction(type, value) {
    global actionQueue, queueRunning
    actionQueue.Push(Map("type", type, "value", value))
    if (!queueRunning) {
        queueRunning := true
        SetTimer(processQueue, -1)
    }
}

processQueue() {
    try {
        global actionQueue, queueRunning, throttlePct

        if (actionQueue.Length = 0) {
            queueRunning := false
            return
        }

        action := actionQueue.RemoveAt(1)

        if (action["type"] = "setPct") {
            throttlePct := action["value"]
            if (throttlePct < 0)
                throttlePct := 0
            if (throttlePct > 100)
                throttlePct := 100
            sendSetSpeedPercent(throttlePct)
        }

        SetTimer(processQueue, -1)
    } catch {
        ; On error, stop the queue to avoid repeated failures killing the script.
        queueRunning := false
    }
}

; -------------------------
; Continuous throttle tracking (estimated)
; -------------------------
ensureWsTimer() {
    global wDown, sDown, tickMs, wsLastTick
    if (!wDown && !sDown)
        return
    if (wsLastTick = 0) {
        wsLastTick := A_TickCount
        SetTimer(wsTick, tickMs)
    }
}

wsTick() {
    try {
        global wDown, sDown, wsLastTick, throttlePct, timeToFullMs

        now := A_TickCount
        dt := now - wsLastTick
        wsLastTick := now

        rate := 100.0 / timeToFullMs

        if (wDown && !sDown)
            throttlePct += rate * dt
        else if (sDown && !wDown)
            throttlePct -= rate * dt

        if (throttlePct < 0)
            throttlePct := 0
        if (throttlePct > 100)
            throttlePct := 100
    } catch {
        ; If wsTick fails, reset tracking so we don't crash.
        wsLastTick := 0
    }
}

handleWDown() {
    global wDown, sentW, throttleUpBaseKey
    if (!wDown) {
        wDown := true
        ensureWsTimer()
    }
    if (!sentW) {
        sendThrottleChordDown(throttleUpBaseKey)
        sentW := true
    }
}

handleWUp() {
    global wDown, sentW, throttleUpBaseKey
    wDown := false
    if (sentW) {
        sendThrottleChordUp(throttleUpBaseKey)
        sentW := false
    }
}

handleSDown() {
    global sDown, sentS, throttleDownBaseKey
    if (!sDown) {
        sDown := true
        ensureWsTimer()
    }
    if (!sentS) {
        sendThrottleChordDown(throttleDownBaseKey)
        sentS := true
    }
}

handleSUp() {
    global sDown, sentS, throttleDownBaseKey
    sDown := false
    if (sentS) {
        sendThrottleChordUp(throttleDownBaseKey)
        sentS := false
    }
}

; -------------------------
; 25% snap logic
; -------------------------
snapDownToBoundary() {
    global throttlePct
    pct := throttlePct
    eps := 0.0001

    remainder := pct - Floor(pct / 25.0) * 25.0

    if (remainder < eps || (25.0 - remainder) < eps)
        target := pct - 25.0
    else
        target := Floor(pct / 25.0) * 25.0

    if (target < 0)
        target := 0

    enqueueAction("setPct", target)
}

snapUpToBoundary() {
    global throttlePct
    pct := throttlePct
    eps := 0.0001

    remainder := pct - Floor(pct / 25.0) * 25.0

    if (remainder < eps || (25.0 - remainder) < eps)
        target := pct + 25.0
    else
        target := Ceil(pct / 25.0) * 25.0

    if (target > 100)
        target := 100

    enqueueAction("setPct", target)
}

; -------------------------
; Step buttons
; -------------------------
stepPressStart(keyName) {
    global stepKeyDown, stepKeyLongFired, longPressMs, stepTimerKey
    if (stepKeyDown.Has(keyName) && stepKeyDown[keyName])
        return
    stepKeyDown[keyName] := true
    stepKeyLongFired[keyName] := false
    stepTimerKey := keyName
    SetTimer(stepLongPressTimer, -longPressMs)
}

stepPressEnd(keyName) {
    global stepKeyDown, stepKeyLongFired
    if (!stepKeyDown.Has(keyName) || !stepKeyDown[keyName])
        return
    stepKeyDown[keyName] := false

    if (!stepKeyLongFired[keyName]) {
        if (keyName = "PgUp")
            snapUpToBoundary()
        else
            snapDownToBoundary()
    }
}

stepLongPressTimer() {
    try {
        global stepTimerKey, stepKeyDown, stepKeyLongFired
        keyName := stepTimerKey
        if (!stepKeyDown.Has(keyName) || !stepKeyDown[keyName])
            return
        stepKeyLongFired[keyName] := true

        if (keyName = "PgUp")
            enqueueAction("setPct", 100)
        else
            enqueueAction("setPct", 0)
    } catch {
    }
}

; -------------------------
; Status.json polling (GuiFocus + OnFoot)
; -------------------------
SetTimer(PollStatus, 25)

PollStatus() {
    try {
        if (!ensureEliteActiveContext())
            return

        global statusJsonPath, lastGuiFocus, lastOnFoot, lastDocked, statusReadOk
        global statusLastGoodTick, statusStaleMs, lastScannerTick

        try {
            txt := FileRead(statusJsonPath, "UTF-8")
        } catch {
            statusReadOk := StatusReadStillOk(statusLastGoodTick, A_TickCount, statusStaleMs)
            return
        }

        gf := -1
        fl := -1
        of := lastOnFoot

        if (RegExMatch(txt, '"GuiFocus"\s*:\s*(\d+)', &mGf))
            gf := Integer(mGf[1])

        if (RegExMatch(txt, '"Flags"\s*:\s*(\d+)', &mFlags))
            fl := Integer(mFlags[1])

        if (RegExMatch(txt, '"OnFoot"\s*:\s*(true|false)', &mOf))
            of := (mOf[1] = "true")

        if (gf >= 0 && fl >= 0) {
            lastGuiFocus := gf
            lastOnFoot := of
            lastDocked := (fl & 1) != 0
            statusReadOk := true
            statusLastGoodTick := A_TickCount
            if (IsScannerGuiFocus(gf))
                lastScannerTick := A_TickCount
        } else {
            ; Half-written file: keep the last good status briefly.
            statusReadOk := StatusReadStillOk(statusLastGoodTick, A_TickCount, statusStaleMs)
        }

        if (statusReadOk && ((lastGuiFocus > 0) || lastDocked || (gateOnFoot && lastOnFoot))) {
            hardReleaseWS()
            joyPrev.Clear()
        }
    } catch {
        ; Swallow unexpected errors to avoid killing the script.
    }
}

; -------------------------
; Optional GUI-assume cooldown
; -------------------------
SetTimer(PollGuiAssume, 10)

PollGuiAssume() {
    try {
        if (!ensureEliteActiveContext())
            return

        global guiAssumeJoyButtons, guiAssumeMs, guiAssumeUntilTick

        for btn in guiAssumeJoyButtons {
            if (GetKeyState(btn, "P")) {
                guiAssumeUntilTick := A_TickCount + guiAssumeMs
                hardReleaseWS()
                joyPrev.Clear()
                return
            }
        }
    } catch {
    }
}

; -------------------------
; Poll Flydigi F7/F9 drive keys -> Ctrl+Alt+S/W
; -------------------------
SetTimer(PollJoyDrive, pollMs)

PollJoyDrive() {
    try {
        if (!ensureEliteActiveContext())
            return

        global driveUpButton, driveDownButton, joyPrev
        global guiDriveUpSent, guiDriveDownSent
        global bChordState, bPrev, xinputButtonsPrev, fssChordState

        upNow := driveKeyPhysDown(driveUpButton)
        dnNow := driveKeyPhysDown(driveDownButton)
        padButtons := ReadXInputButtons()
        ; Select+Y is the Flydigi profile switch: Select held while Y (J) is down
        ; marks the press consumed so releasing Y does not engage FSD.
        if (XInputButtonDown(padButtons, XINPUT_GAMEPAD_BACK))
            fssChordState.Handle("PROFILE_SWITCH")
        bNow := XInputButtonDown(padButtons, XINPUT_GAMEPAD_B)
        nativeFaceModifierNow := XInputButtonDown(padButtons, XINPUT_GAMEPAD_A)
            || XInputButtonDown(padButtons, XINPUT_GAMEPAD_X)
        upPrev := joyPrev.Has(driveUpButton) ? joyPrev[driveUpButton] : false
        dnPrev := joyPrev.Has(driveDownButton) ? joyPrev[driveDownButton] : false

        if (!translationAllowed()) {
            global sentW, sentS, wDown, sDown, chordHoldCount
            if (sentW || sentS || wDown || sDown || chordHoldCount > 0) {
                hardReleaseWS()
            }

            ; In Elite GUI screens, repurpose throttle inputs to panel-tab keys.
            if (isEliteGuiFocusActive()) {
                if (upNow && !upPrev)
                    sendGuiDriveDown("up")

                if (dnNow && !dnPrev)
                    sendGuiDriveDown("down")

                joyPrev[driveUpButton] := upNow
                joyPrev[driveDownButton] := dnNow
                xinputButtonsPrev := padButtons
                return
            }

            ; Not in GUI mode: ensure fallback GUI keys are released.
            if (!upNow || !upPrev)
                sendGuiDriveUp("up")
            if (!dnNow || !dnPrev)
                sendGuiDriveUp("down")

            joyPrev.Clear()
            bPrev := bNow
            xinputButtonsPrev := padButtons
            bChordState.Reset()
            return
        }

        ; Y held since before translation came back on: let it make chords, but not engage FSD.
        if (jHeldFromScanner && !fssChordState.yHeld)
            fssChordState.Handle("Y_DOWN_CONSUMED")

        if (bNow && !bPrev)
            bChordState.Handle("B_DOWN")

        if (bNow) {
            if (upNow && !upPrev)
                bChordState.Handle("RB_DOWN")
            if (dnNow && !dnPrev)
                bChordState.Handle("LB_DOWN")
            if (XInputButtonDown(padButtons, XINPUT_GAMEPAD_DPAD_UP)
                && !XInputButtonDown(xinputButtonsPrev, XINPUT_GAMEPAD_DPAD_UP))
                bChordState.Handle("DPAD_UP")
            else if (XInputButtonDown(padButtons, XINPUT_GAMEPAD_DPAD_DOWN)
                && !XInputButtonDown(xinputButtonsPrev, XINPUT_GAMEPAD_DPAD_DOWN))
                bChordState.Handle("DPAD_DOWN")
            else if (XInputButtonDown(padButtons, XINPUT_GAMEPAD_DPAD_LEFT)
                && !XInputButtonDown(xinputButtonsPrev, XINPUT_GAMEPAD_DPAD_LEFT))
                bChordState.Handle("DPAD_LEFT")
            else if (XInputButtonDown(padButtons, XINPUT_GAMEPAD_DPAD_RIGHT)
                && !XInputButtonDown(xinputButtonsPrev, XINPUT_GAMEPAD_DPAD_RIGHT))
                bChordState.Handle("DPAD_RIGHT")
        }

        if (upNow && !upPrev)
            handleFlightRbDown()
        else if (!upNow && upPrev)
            handleFlightRbUp()

        if (dnNow && !dnPrev)
            handleSDown()
        else if (!dnNow && dnPrev)
            handleSUp()

        if (!bNow && !nativeFaceModifierNow) {
            if (XInputButtonDown(padButtons, XINPUT_GAMEPAD_DPAD_LEFT)
                && !XInputButtonDown(xinputButtonsPrev, XINPUT_GAMEPAD_DPAD_LEFT))
                handleFlightDpad("left")
            else if (XInputButtonDown(padButtons, XINPUT_GAMEPAD_DPAD_RIGHT)
                && !XInputButtonDown(xinputButtonsPrev, XINPUT_GAMEPAD_DPAD_RIGHT))
                handleFlightDpad("right")
            else if (XInputButtonDown(padButtons, XINPUT_GAMEPAD_DPAD_UP)
                && !XInputButtonDown(xinputButtonsPrev, XINPUT_GAMEPAD_DPAD_UP))
                handleFlightDpad("up")
            else if (XInputButtonDown(padButtons, XINPUT_GAMEPAD_DPAD_DOWN)
                && !XInputButtonDown(xinputButtonsPrev, XINPUT_GAMEPAD_DPAD_DOWN))
                handleFlightDpad("down")
        }

        if (!bNow && bPrev && bChordState.Handle("B_UP") = "BOOST")
            sendCtrlAltKeyTap("b", "Boost (B release)")

        joyPrev[driveUpButton] := upNow
        joyPrev[driveDownButton] := dnNow
        bPrev := bNow
        xinputButtonsPrev := padButtons
    } catch {
    }
}

; -------------------------
; Indicators (XLT + emitted chord)
; -------------------------
SetTimer(UpdateIndicators, 200)

UpdateIndicators() {
    try {
        if (!ensureEliteActiveContext())
            return

        global showXltIndicator, xltTipId, xltTipX, xltTipY
        global showEmitIndicator, emitTipId, emitTipX, emitTipY
        global sentW, sentS, statusReadOk, lastGuiFocus, lastOnFoot
        global throttlePct, driveUpButton, driveDownButton
        global throttleUpBaseKey, throttleDownBaseKey
        global lastPulseEmitLabel, lastPulseEmitTick, pulseEmitShowMs

        if (showXltIndicator) {
            if (translationAllowed()) {
                txt := "XLT: ON  thr~" Format("{:.0f}", throttlePct) "%"
            } else {
                why := translationBlockReason()
                txt := "XLT: OFF" (why != "" ? "  (" why ")" : "")
            }
            if (statusReadOk)
                txt .= "`nStatus  GF=" lastGuiFocus "  OnFoot=" (lastOnFoot ? "1" : "0")
            else
                txt .= "`nStatus  (unreadable — gating conservative)"
            guiTab := isEliteGuiFocusActive()
            upHeld := driveKeyPhysDown(driveUpButton)
            dnHeld := driveKeyPhysDown(driveDownButton)
            pgUp := vkAsyncDown(0x21)
            pgDn := vkAsyncDown(0x22)
            txt .= "`nIn:  " driveUpButton "=" (upHeld ? "+" : ".") "  " driveDownButton "=" (dnHeld ? "+" : ".")
                "  PgUp=" (pgUp ? "+" : ".") "  PgDn=" (pgDn ? "+" : ".")
                (guiTab ? "  [GUI]" : "")
            if (sentW)
                outNow := "Ctrl+Alt+" StrUpper(throttleUpBaseKey) " (hold)"
            else if (sentS)
                outNow := "Ctrl+Alt+" StrUpper(throttleDownBaseKey) " (hold)"
            else
                outNow := "(no throttle chord)"
            txt .= "`nOut: " outNow
            age := A_TickCount - lastPulseEmitTick
            if (lastPulseEmitLabel != "" && age >= 0 && age < pulseEmitShowMs)
                txt .= "`nLast: " lastPulseEmitLabel "  (" Format("{:.1f}", age / 1000) "s ago)"
            else
                txt .= "`nLast: —"
            ToolTip(txt, xltTipX, xltTipY, xltTipId)
        } else {
            ToolTip(,,, xltTipId)
        }

        if (showEmitIndicator) {
            if (sentW)
                ToolTip("CA+W ▶", emitTipX, emitTipY, emitTipId)
            else if (sentS)
                ToolTip("CA+S ◀", emitTipX, emitTipY, emitTipId)
            else
                ToolTip(,,, emitTipId)
        } else {
            ToolTip(,,, emitTipId)
        }
    } catch {
    }
}

; -------------------------
; Elite-active hotkeys
; -------------------------
#HotIf isEliteActive()

$^v::elitePasteOnce()

; Step keys only when translation is allowed
#HotIf translationAllowed()

; Flydigi maps physical Y to J. Swallow J while translation is on so Y+RB can
; enter FSS without also engaging FSD. Ignore J auto-repeat or AHK shows a
; "too many hotkeys" dialog while Y is held for map chords.
$*j::{
    global yHotkeyHeld
    if (yHotkeyHeld || jHeldFromScanner)
        return
    yHotkeyHeld := true
    handleFlightYDown()
}
$*j up::{
    global yHotkeyHeld, jHeldFromScanner
    yHotkeyHeld := false
    jHeldFromScanner := false
    handleFlightYUp()
}

$*PgUp::{
    if (A_PriorHotkey = A_ThisHotkey && A_TimeSincePriorHotkey >= 0 && A_TimeSincePriorHotkey < 50)
        return
    stepPressStart("PgUp")
}
$*PgUp up:: stepPressEnd("PgUp")

$*PgDn::{
    if (A_PriorHotkey = A_ThisHotkey && A_TimeSincePriorHotkey >= 0 && A_TimeSincePriorHotkey < 50)
        return
    stepPressStart("PgDn")
}
$*PgDn up:: stepPressEnd("PgDn")

#HotIf

; In the scanners (and until Status.json says they are closed) translation is off, but
; a raw J would still engage or drop supercruise. Tried only when the J above is not active.
#HotIf scannerBlocksJ()

$*j::{
    global jHeldFromScanner
    jHeldFromScanner := true
}
$*j up::{
    global jHeldFromScanner
    jHeldFromScanner := false
}

#HotIf
