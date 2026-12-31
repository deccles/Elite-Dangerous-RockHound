package org.dce.ed.exec;

import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Supplier;

import javax.swing.SwingUtilities;
import javax.swing.Timer;

import org.dce.ed.EdoTestFlags;
import org.dce.ed.logreader.EliteEventType;
import org.dce.ed.logreader.EliteLogEvent;
import org.dce.ed.logreader.OwnedFleetCarrierTracker;

import org.dce.ed.exec.placeholder.ExecPlaceholderContext;
import org.dce.ed.exec.placeholder.ExecPlaceholderResolver;

import com.google.gson.JsonObject;

/**
 * Dispatches configured JAR launches for {@link ExecTriggerId} events.
 */
public final class ExecTriggerService {

    private final ExecBindingsStore store;
    private final CarrierFuelTracker fuelTracker = new CarrierFuelTracker();
    private final StoredShipsTracker storedShips = new StoredShipsTracker();
    private final SystemStations systemStations = new SystemStations();
    private final StationSignals stationSignals = new StationSignals();
    private final BookedCarrierJump bookedJump = new BookedCarrierJump();
    private volatile Supplier<ExecBindingsConfig> configSupplier;
    private volatile Consumer<String> statusListener;
    private volatile Supplier<String> carrierSystemSupplier;
    private volatile ExecPlaceholderContext placeholderContext;

    private final CopyOnWriteArrayList<Timer> scheduledExecTimers = new CopyOnWriteArrayList<>();
    private final ScriptQueue queue = new ScriptQueue(this::start, this::outdated, this::publishStatus);
    private volatile Runnable activityListener;
    private final CopyOnWriteArrayList<Runnable> bindingsChangedListeners = new CopyOnWriteArrayList<>();

    public ExecTriggerService() {
        this(new ExecBindingsStore());
    }

    ExecTriggerService(ExecBindingsStore store) {
        this.store = store;
    }

    public void setConfigSupplier(Supplier<ExecBindingsConfig> configSupplier) {
        this.configSupplier = configSupplier;
    }

    public void setStatusListener(Consumer<String> statusListener) {
        this.statusListener = statusListener;
    }

    /** Fired on EDT when a script starts, stops, or a delayed launch is scheduled/cancelled. */
    public void setActivityListener(Runnable activityListener) {
        this.activityListener = activityListener;
    }

    /** Register for Preferences / install changes that affect overlay Exec buttons. */
    public void addBindingsChangedListener(Runnable listener) {
        if (listener != null) {
            bindingsChangedListeners.addIfAbsent(listener);
        }
    }

    public void removeBindingsChangedListener(Runnable listener) {
        bindingsChangedListeners.remove(listener);
    }

    /** Notify overlay hosts to rebuild Exec buttons (EDT). */
    public void fireBindingsChanged() {
        for (Runnable listener : bindingsChangedListeners) {
            if (listener == null) {
                continue;
            }
            if (SwingUtilities.isEventDispatchThread()) {
                listener.run();
            } else {
                SwingUtilities.invokeLater(listener);
            }
        }
    }

    /** True when an exec child process is running or a delayed launch timer is active. */
    public boolean hasActiveScripts() {
        if (queue.busy() || JarExecRunner.runningProcessCount() > 0) {
            return true;
        }
        for (Timer timer : scheduledExecTimers) {
            if (timer != null && timer.isRunning()) {
                return true;
            }
        }
        return false;
    }

    public void setCarrierSystemSupplier(Supplier<String> carrierSystemSupplier) {
        this.carrierSystemSupplier = carrierSystemSupplier;
    }

    public void setPlaceholderContext(ExecPlaceholderContext placeholderContext) {
        this.placeholderContext = placeholderContext;
    }

    public ExecPlaceholderContext placeholderContext() {
        return placeholderContext;
    }

    /** Live placeholder values for UI tooltips (no launch context). */
    public Map<String, String> resolvePlaceholdersForUi() {
        return ExecPlaceholderResolver.resolveAll(placeholderContext, null);
    }

    public SystemStations systemStations() {
        return systemStations;
    }

    StationSignals stationSignals() {
        return stationSignals;
    }

    public BookedCarrierJump bookedJump() {
        return bookedJump;
    }

    /** Cancels the jump that the binding of that id booked, with the program that booked it. */
    public void cancelBookedJump(String bindingId) {
        for (ExecBinding binding : currentConfig().getBindings()) {
            if (binding != null && binding.getId() != null && binding.getId().equals(bindingId)) {
                ExecBinding cancel = new ExecBinding();
                cancel.setName("Cancel");
                cancel.setProgramName(binding.getProgramName());
                cancel.setJarPath(binding.getJarPath());
                cancel.setProgramArgs(BookedCarrierJump.CANCEL_ARGS);
                runBindingNowInternal(cancel, null);
                return;
            }
        }
        publishStatus("Action no longer configured.");
    }

    /** Ticks or unticks an option of a binding's script, and saves that; tells the binding as it is now, or null. */
    ExecBinding setScriptOption(String bindingId, String symbol, boolean on) {
        ExecBindingsConfig config = currentConfig();
        for (ExecBinding binding : config.getBindings()) {
            if (binding != null && bindingId.equals(binding.getId())) {
                binding.setScriptOption(symbol, on);
                try {
                    store.save(config);
                } catch (java.io.IOException e) {
                    publishStatus("Option not saved: " + e.getMessage());
                }
                return binding;
            }
        }
        publishStatus("Action no longer configured.");
        return null;
    }

    public StoredShipsTracker storedShips() {
        return storedShips;
    }

    public CarrierFuelTracker fuelTracker() {
        return fuelTracker;
    }

    /** Loads the carrier's fuel level (owned carrier when known) where the ships are, and the stations in orbit, from recent journals. */
    public void bootstrapFuelFromJournal(OwnedFleetCarrierTracker ownedTracker) {
        CarrierFuelJournalBootstrap.replayInto(fuelTracker, storedShips, stationSignals, ownedTracker);
    }

    public ExecBindingsStore store() {
        return store;
    }

    public void onCopyNextDestination(ExecTriggerId triggerId, String destination) {
        if (triggerId == null || destination == null || destination.isBlank()) {
            return;
        }
        if (triggerId != ExecTriggerId.ROUTE_COPY_NEXT_DESTINATION
                && triggerId != ExecTriggerId.FLEET_CARRIER_COPY_NEXT_DESTINATION) {
            return;
        }
        String trimmed = destination.trim();
        fireTrigger(triggerId, ExecLaunchContext.builder(triggerId)
                .clipboard(trimmed)
                .build());
    }

    /**
     * Ship hyperspace arrival ({@code FSDJump}). Does not fire for fleet carrier jumps.
     * {@code nextDestination} is the next hop on the ship Route tab (may be blank at end of route).
     */
    public void onShipJumpComplete(String nextDestination) {
        fireShipJumpTrigger(ExecTriggerId.SHIP_JUMP_COMPLETE, nextDestination);
    }

    /**
     * Ship hyperspace arrival while a custom Route-tab list is active (paste/reorder).
     * Does not fire for a game-loaded {@code NavRoute} or for fleet carrier jumps.
     */
    public void onCustomRouteJumpComplete(String nextDestination) {
        fireShipJumpTrigger(ExecTriggerId.CUSTOM_ROUTE_JUMP_COMPLETE, nextDestination);
    }

    private void fireShipJumpTrigger(ExecTriggerId triggerId, String nextDestination) {
        ExecLaunchContext.Builder builder = ExecLaunchContext.builder(triggerId)
                .carrierSystemName(carrierSystemName())
                .carrierCallsign(fuelTracker.getLastKnownCallsign())
                .carrierName(fuelTracker.getLastKnownCarrierName());
        fireTrigger(triggerId, builder.build());
    }

    /** Fires enabled bindings whose shortcut key matches (global F-key hook). */
    public void onShortcutKeyPressed(int keyCode) {
        if (!ExecShortcutKeys.isSupported(keyCode)) {
            return;
        }
        ExecBindingsConfig config = currentConfig();
        for (ExecBinding binding : config.getBindings()) {
            if (binding == null || !binding.isEnabled() || binding.getTrigger() != ExecTriggerId.SHORTCUT_KEY) {
                continue;
            }
            if (binding.getShortcutKeyCode() != keyCode) {
                continue;
            }
            ExecLaunchContext context = ExecLaunchContext.builder(ExecTriggerId.SHORTCUT_KEY)
                    .carrierSystemName(carrierSystemName())
                    .carrierFuelLevel(fuelTracker.getLastKnownFuelLevel() >= 0
                            ? Integer.valueOf(fuelTracker.getLastKnownFuelLevel()) : null)
                    .carrierFuelThreshold(config.getFleetTritiumLowThreshold())
                    .carrierCallsign(fuelTracker.getLastKnownCallsign())
                    .carrierName(fuelTracker.getLastKnownCarrierName())
                    .build();
            scheduleAndRun(binding, mergeContext(context, binding));
        }
    }

    public void onFleetCooldownComplete() {
        if (bookedJump.takeCancelledByButton()) {
            return;
        }
        fireTrigger(ExecTriggerId.FLEET_COOLDOWN_COMPLETE, buildFleetCooldownLaunchContext());
    }

    ExecLaunchContext buildFleetCooldownLaunchContext() {
        return ExecLaunchContext.builder(ExecTriggerId.FLEET_COOLDOWN_COMPLETE)
                .carrierSystemName(carrierSystemName())
                .carrierCallsign(fuelTracker.getLastKnownCallsign())
                .carrierName(fuelTracker.getLastKnownCarrierName())
                .build();
    }

    public void onJournalEvent(EliteLogEvent event, OwnedFleetCarrierTracker ownedTracker) {
        if (event == null) {
            return;
        }
        if (event.getRawJson() != null) {
            storedShips.observe(event.getRawJson());
            stationSignals.observe(event.getRawJson());
            bookedJump.observe(event.getRawJson(), ownedTracker != null ? ownedTracker.getOwnedCarrierId() : 0L,
                    java.time.Instant.now());
            fuelTracker.estimator().observe(event.getRawJson(),
                    ownedTracker != null ? ownedTracker.getOwnedCarrierId() : 0L);
        }
        if (event.getType() == EliteEventType.CARRIER_STATS) {
            handleCarrierStatsTritium(event, ownedTracker);
        }
        dispatchJournalEventBindings(event);
    }

    private void handleCarrierStatsTritium(EliteLogEvent event, OwnedFleetCarrierTracker ownedTracker) {
        JsonObject raw = event.getRawJson();
        if (raw == null) {
            return;
        }
        ExecBindingsConfig config = currentConfig();
        long ownedId = ownedTracker != null ? ownedTracker.getOwnedCarrierId() : 0L;
        boolean crossedLow = fuelTracker.updateFromCarrierStats(
                raw,
                ownedId,
                config.getFleetTritiumLowThreshold(),
                config.getFleetTritiumLowHysteresis());
        if (!crossedLow) {
            return;
        }
        fireTrigger(ExecTriggerId.FLEET_TRITIUM_LOW, ExecLaunchContext.builder(ExecTriggerId.FLEET_TRITIUM_LOW)
                .carrierSystemName(carrierSystemName())
                .carrierFuelLevel(fuelTracker.getLastKnownFuelLevel())
                .carrierFuelThreshold(config.getFleetTritiumLowThreshold())
                .carrierCallsign(CarrierFuelTracker.callsignFromJson(raw))
                .carrierName(CarrierFuelTracker.carrierNameFromJson(raw))
                .build());
    }

    private void dispatchJournalEventBindings(EliteLogEvent event) {
        EliteEventType type = event.getType();
        if (type == null || type == EliteEventType.UNKNOWN) {
            return;
        }
        ExecBindingsConfig config = currentConfig();
        for (ExecBinding binding : config.getBindings()) {
            if (binding == null || !binding.isEnabled() || binding.getTrigger() != ExecTriggerId.JOURNAL_EVENT) {
                continue;
            }
            if (!binding.matchesJournalEvent(type)) {
                continue;
            }
            JsonObject raw = event.getRawJson();
            ExecLaunchContext launchContext = buildJournalEventLaunchContext(event);
            Map<String, String> placeholders = ExecPlaceholderResolver.resolveAll(placeholderContext, launchContext);
            if (raw != null && !binding.matchesJournalAttributes(raw, placeholders)) {
                continue;
            }
            ExecLaunchContext context = mergeContext(launchContext, binding);
            scheduleAndRun(binding, context);
        }
    }

    private ExecLaunchContext buildJournalEventLaunchContext(EliteLogEvent event) {
        ExecLaunchContext.Builder builder = ExecLaunchContext.builder(ExecTriggerId.JOURNAL_EVENT)
                .carrierSystemName(carrierSystemName())
                .journalEventType(event.getType())
                .carrierCallsign(fuelTracker.getLastKnownCallsign())
                .carrierName(fuelTracker.getLastKnownCarrierName());
        if (event.getType() == EliteEventType.CARRIER_STATS) {
            JsonObject raw = event.getRawJson();
            int fuel = CarrierFuelTracker.fuelLevelFromJson(raw);
            if (fuel >= 0) {
                builder.carrierFuelLevel(fuel);
            }
            String callsign = CarrierFuelTracker.callsignFromJson(raw);
            if (callsign != null && !callsign.isBlank()) {
                builder.carrierCallsign(callsign);
            }
            String name = CarrierFuelTracker.carrierNameFromJson(raw);
            if (name != null && !name.isBlank()) {
                builder.carrierName(name);
            }
        }
        return builder.build();
    }

    public void runBindingNow(ExecBinding binding) {
        if (binding == null) {
            publishStatus("Select a row to run.");
            return;
        }
        runBindingNowInternal(binding, null);
    }

    /** Run a configured binding by persisted id (Control Panel buttons). */
    public void runBindingNowById(String bindingId) {
        runBindingNowById(bindingId, null);
    }

    /** @param picked value of {@code $PICK_BODY} or {@code $PICK_SHIP}, or null */
    public void runBindingNowById(String bindingId, String picked) {
        if (bindingId == null || bindingId.isBlank()) {
            publishStatus("Action not configured.");
            return;
        }
        ExecBindingsConfig config = currentConfig();
        for (ExecBinding binding : config.getBindings()) {
            if (binding != null && bindingId.equals(binding.getId())) {
                runBindingNowInternal(binding, picked);
                return;
            }
        }
        publishStatus("Action no longer configured.");
    }

    /**
     * Stops rogue exec programs: cancels pending delayed launches and kills running child processes.
     *
     * @return user-facing status for the overlay bar
     */
    public String killRunningScripts() {
        // Those waiting count as scheduled; they go first, or the next would start when this one stops.
        int cancelledTimers = queue.clear() + cancelPendingExecTimers();
        int killedProcesses = JarExecRunner.killRunningProcesses();
        if (cancelledTimers == 0 && killedProcesses == 0) {
            return "No scripts running.";
        }
        StringBuilder sb = new StringBuilder("Stopped ");
        if (killedProcesses > 0) {
            sb.append(killedProcesses).append(killedProcesses == 1 ? " script" : " scripts");
        }
        if (cancelledTimers > 0) {
            if (killedProcesses > 0) {
                sb.append(" and cancelled ");
            } else {
                sb.append("cancelled ");
            }
            sb.append(cancelledTimers).append(cancelledTimers == 1 ? " scheduled launch" : " scheduled launches");
        }
        sb.append('.');
        String message = sb.toString();
        publishStatus(message);
        notifyActivityChanged();
        return message;
    }

    private void runBindingNowInternal(ExecBinding binding, String picked) {
        ExecBindingsConfig config = currentConfig();
        ExecLaunchContext.Builder builder = ExecLaunchContext.builder(ExecTriggerId.MANUAL)
                .carrierSystemName(carrierSystemName())
                .carrierFuelLevel(fuelTracker.getLastKnownFuelLevel() >= 0
                        ? Integer.valueOf(fuelTracker.getLastKnownFuelLevel()) : null)
                .carrierFuelThreshold(config.getFleetTritiumLowThreshold())
                .carrierCallsign(fuelTracker.getLastKnownCallsign())
                .carrierName(fuelTracker.getLastKnownCarrierName())
                .picked(picked);
        // Manual runs (Control Panel / Run now) skip binding delay; delay applies only to triggers.
        launch(binding, builder.build());
    }

    private void fireTrigger(ExecTriggerId triggerId, ExecLaunchContext baseContext) {
        ExecBindingsConfig config = currentConfig();
        for (ExecBinding binding : config.getBindings()) {
            if (binding == null || !binding.isEnabled() || binding.getTrigger() != triggerId) {
                continue;
            }
            ExecLaunchContext context = mergeContext(baseContext, binding);
            scheduleAndRun(binding, context);
        }
    }

    private ExecLaunchContext mergeContext(ExecLaunchContext base, ExecBinding binding) {
        return ExecLaunchContext.builder(base.getTrigger())
                .delayMs(binding.getDelayMs())
                .firedAt(base.getFiredAt())
                .carrierSystemName(base.getCarrierSystemName())
                .carrierFuelLevel(base.getCarrierFuelLevel())
                .carrierFuelThreshold(base.getCarrierFuelThreshold())
                .carrierCallsign(base.getCarrierCallsign())
                .carrierName(base.getCarrierName())
                .clipboard(base.getClipboard())
                .journalEventType(base.getJournalEventType())
                .build();
    }

    /** Whether {@code binding} would move the carrier on from a stop where it is to wait; tells so. */
    private boolean holds(ExecBinding binding) {
        ExecPlaceholderContext ctx = placeholderContext();
        String at = ctx != null && BookedCarrierJump.books(binding) ? ctx.fleetHeldAt() : null;
        if (at != null) {
            publishStatus("Holding at " + at + ": press " + binding.controlPanelLabel() + " to go on.");
        }
        return at != null;
    }

    /** For triggers only: a script started by hand does not come here. */
    private void scheduleAndRun(ExecBinding binding, ExecLaunchContext context) {
        if (holds(binding)) {
            return;
        }
        int delay = binding.getDelayMs();
        if (delay <= 0) {
            launch(binding, context);
            return;
        }
        publishStatus("Scheduled " + binding.getTrigger().getLabel() + " in " + (delay / 1000) + "s…");
        Timer timer = new Timer(delay, e -> {
            if (!holds(binding)) { // it may have been set while this waited
                launch(binding, context);
            }
        });
        timer.setRepeats(false);
        trackExecTimer(timer);
        timer.start();
        notifyActivityChanged();
    }

    private void trackExecTimer(Timer timer) {
        scheduledExecTimers.add(timer);
        timer.addActionListener(e -> {
            scheduledExecTimers.remove(timer);
            notifyActivityChanged();
        });
        notifyActivityChanged();
    }

    private int cancelPendingExecTimers() {
        int cancelled = 0;
        for (Timer timer : scheduledExecTimers) {
            if (timer != null && timer.isRunning()) {
                timer.stop();
                cancelled++;
            }
        }
        scheduledExecTimers.clear();
        return cancelled;
    }

    /** The script that gets away from an interdiction cannot wait: it stops the others. */
    private static final String URGENT_SCRIPT = "interdiction-evade";

    /** Starts a script now, or once those before it have ended. Programs that are no scripts do not wait. */
    private void launch(ExecBinding binding, ExecLaunchContext context) {
        String script = playScriptName(binding.getProgramArgs());
        if (EdoTestFlags.isolateUi() && testRunner == null) {
            // A test that opens the overlay reads the real journal and bindings: never act on the real game.
            publishStatus("Running " + runningLabel(binding) + "…");
            if (!withoutDestination(binding, context)) {
                bookedJump.launched(binding, java.time.Instant.now());
            }
            notifyActivityChanged();
            return;
        }
        ScriptQueue.Entry e = new ScriptQueue.Entry(binding, context, expandedArgs(binding, context),
                context.getTrigger() == ExecTriggerId.MANUAL || context.getTrigger() == ExecTriggerId.SHORTCUT_KEY);
        if (script == null) {
            publishStatus("Running " + e.label() + "…");
            start(e, this::publishStatus);
        } else if (script.startsWith(URGENT_SCRIPT) && !queue.running(e)) {
            queue.clear();
            JarExecRunner.killRunningProcesses();
            queue.replaceAll(e);
        } else {
            queue.add(e);
        }
        notifyActivityChanged();
    }

    /** Runs scripts in tests, in place of {@link JarExecRunner}. */
    java.util.function.BiConsumer<ScriptQueue.Entry, Consumer<String>> testRunner;

    private void start(ScriptQueue.Entry e, Consumer<String> ended) {
        if (!withoutDestination(e.binding(), e.context())) {
            bookedJump.launched(e.binding(), java.time.Instant.now());
        }
        if (testRunner != null) {
            testRunner.accept(e, ended);
            return;
        }
        JarExecRunner.runAsync(e.binding(), e.context(), placeholderContext,
                this::notifyActivityChanged,
                result -> SwingUtilities.invokeLater(() -> {
                    ended.accept(completionStatus(result));
                    notifyActivityChanged();
                }));
    }

    /** Why a script that has waited for others is not to be started any more, or null. */
    private String outdated(ScriptQueue.Entry e) {
        if (BookedCarrierJump.books(e.binding())) {
            if (e.byHand()) {
                // The destination was asked for when the button was pressed; the carrier may have moved on since.
                return e.args().equals(expandedArgs(e.binding(), e.context())) ? null : "its destination has changed";
            }
            String at = placeholderContext != null ? placeholderContext.fleetHeldAt() : null;
            return at != null ? "holding at " + at
                    : bookedJump.booked(java.time.Instant.now()) ? "a jump is booked already" : null;
        }
        return !e.byHand() && e.context().getJournalEventType() == EliteEventType.DOCKED && "false".equalsIgnoreCase(
                ExecPlaceholderResolver.resolveOne(placeholderContext, null,
                        org.dce.ed.exec.placeholder.ExecPlaceholderId.DOCKED)) ? "you have undocked" : null;
    }

    private java.util.List<String> expandedArgs(ExecBinding binding, ExecLaunchContext context) {
        return org.dce.ed.exec.placeholder.ExecPlaceholderSubstitutor.expandProgramArgs(
                binding.getProgramArgs(), placeholderContext, context,
                ExecPlaceholderResolver.resolveAll(placeholderContext, context));
    }

    /** A jump script started without a destination, as the cooldown does when no route is loaded, does nothing. */
    boolean withoutDestination(ExecBinding binding, ExecLaunchContext context) {
        if (!BookedCarrierJump.books(binding)) {
            return false;
        }
        java.util.List<String> args = expandedArgs(binding, context);
        int destination = args.indexOf("--play") + 2;
        return destination >= args.size() || ExecPlaceholderResolver.UNKNOWN.equalsIgnoreCase(args.get(destination));
    }

    static String completionStatus(JarExecRunner.RunResult result) {
        if (result == null || result.exitCode() == 0 || JarExecRunner.isUserCancelled(result)) {
            return "";
        }
        return "Failed: " + JarExecRunner.formatConciseStatus(result);
    }

    private ExecBindingsConfig currentConfig() {
        Supplier<ExecBindingsConfig> supplier = configSupplier;
        if (supplier != null) {
            ExecBindingsConfig config = supplier.get();
            if (config != null) {
                return config;
            }
        }
        return store.load();
    }

    private String carrierSystemName() {
        Supplier<String> supplier = carrierSystemSupplier;
        if (supplier == null) {
            return null;
        }
        String name = supplier.get();
        return name != null && !name.isBlank() ? name.trim() : null;
    }

    private void publishStatus(String message) {
        Consumer<String> listener = statusListener;
        if (listener != null && message != null) {
            listener.accept(message);
        }
    }

    private void notifyActivityChanged() {
        Runnable listener = activityListener;
        if (listener == null) {
            return;
        }
        if (SwingUtilities.isEventDispatchThread()) {
            listener.run();
        } else {
            SwingUtilities.invokeLater(listener);
        }
    }

    /** Status-bar label: binding name, else {@code --play} script, else catalog/jar name. */
    static String runningLabel(ExecBinding binding) {
        if (binding == null) {
            return "(no program)";
        }
        String name = binding.getName();
        if (name != null && !name.isBlank()) {
            return name.trim();
        }
        String playScript = playScriptName(binding.getProgramArgs());
        if (playScript != null) {
            return playScript;
        }
        String programName = binding.getProgramName();
        if (programName != null && !programName.isBlank()) {
            return programName.trim();
        }
        return shortProgramName(binding.getJarPath());
    }

    /** {@code --play <script>} token from RoboHound-style args, or {@code null}. */
    static String playScriptName(String programArgs) {
        if (programArgs == null || programArgs.isBlank()) {
            return null;
        }
        String[] tokens = programArgs.trim().split("\\s+");
        for (int i = 0; i < tokens.length - 1; i++) {
            if ("--play".equalsIgnoreCase(tokens[i]) && tokens[i + 1] != null && !tokens[i + 1].isBlank()) {
                return tokens[i + 1].trim();
            }
        }
        return null;
    }

    private static String shortProgramName(String programPath) {
        if (programPath == null || programPath.isBlank()) {
            return "(no program)";
        }
        int slash = Math.max(programPath.lastIndexOf('/'), programPath.lastIndexOf('\\'));
        return slash >= 0 ? programPath.substring(slash + 1) : programPath;
    }
}
