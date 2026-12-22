package org.dce.ed.exec;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/** Scripts press keys in the one game, so they run one at a time: the others wait, in the order they came. */
final class ScriptQueue {

    /**
     * @param args   what the script was going to be given when it was asked for
     * @param byHand started with a button or a key, not by a trigger
     */
    record Entry(ExecBinding binding, ExecLaunchContext context, List<String> args, boolean byHand) {

        String label() {
            return ExecTriggerService.runningLabel(binding);
        }

        private boolean sameScript(Entry other) {
            return other != null && Objects.equals(binding.getId(), other.binding.getId())
                    && Objects.equals(binding.getProgramArgs(), other.binding.getProgramArgs());
        }
    }

    private final BiConsumer<Entry, Consumer<String>> start;
    private final Function<Entry, String> outdated;
    private final Consumer<String> status;
    private final List<Entry> waiting = new ArrayList<>();
    private Entry running;

    /**
     * @param start    starts a script, and tells when it has ended with "" or why it failed
     * @param outdated why a script that has waited is not to be started any more, or null
     */
    ScriptQueue(BiConsumer<Entry, Consumer<String>> start, Function<Entry, String> outdated,
            Consumer<String> status) {
        this.start = start;
        this.outdated = outdated;
        this.status = status;
    }

    synchronized boolean busy() {
        return running != null;
    }

    synchronized boolean running(Entry e) {
        return e.sameScript(running);
    }

    synchronized void add(Entry e) {
        if (running == null) {
            run(e, "");
            return;
        }
        if (e.sameScript(running)) {
            if (e.byHand()) {
                status.accept(e.label() + " is already running.");
            }
            return;
        }
        for (int i = 0; i < waiting.size(); i++) {
            Entry w = waiting.get(i);
            if (!e.sameScript(w)) {
                continue;
            }
            if (e.byHand() && w.byHand() && e.args().equals(w.args())) {
                waiting.remove(i);
                status.accept(e.label() + " no longer waits. " + now());
            } else if (e.byHand()) {
                waiting.set(i, e); // wanted for sure now, or with another choice
                status.accept(now());
            }
            return;
        }
        waiting.add(e);
        status.accept(now());
    }

    /** Runs {@code e} now; the caller has stopped the script that was running. */
    synchronized void replaceAll(Entry e) {
        clear();
        run(e, "");
    }

    /** Forgets the running script and those waiting. @return how many were waiting */
    synchronized int clear() {
        int n = waiting.size();
        waiting.clear();
        running = null;
        return n;
    }

    private void run(Entry e, String before) {
        running = e;
        status.accept(before + now());
        start.accept(e, failure -> ended(e, failure));
    }

    private synchronized void ended(Entry e, String failure) {
        if (running != e) {
            return; // stopped, and perhaps another was started since
        }
        running = null;
        StringBuilder told = new StringBuilder(failure);
        while (!waiting.isEmpty()) {
            Entry next = waiting.remove(0);
            String why = outdated.apply(next);
            if (why == null) {
                run(next, told.isEmpty() ? "" : told + " | ");
                return;
            }
            told.append(told.isEmpty() ? "" : " | ").append(next.label()).append(" skipped: ").append(why);
        }
        status.accept(told.toString());
    }

    private String now() {
        String s = "Running " + running.label() + "…";
        return waiting.isEmpty() ? s : s + " Next: " + String.join(", ", waiting.stream().map(Entry::label).toList());
    }
}
