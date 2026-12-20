package org.dce.ed.util;

import java.awt.Component;
import java.awt.Window;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import javax.swing.SwingUtilities;

import org.dce.ed.DecoratedOverlayDialog;
import org.dce.ed.EliteDangerousOverlay;
import org.dce.ed.OverlayFrame;

/**
 * Relaunches the overlay executable (installed build) or the dev classpath entry point.
 */
public final class OverlayAppRestart {

    private static final String PACKAGED_EXE_NAME = "RockHound.exe";

    private OverlayAppRestart() {
    }

    public static void restart(Component parent) throws IOException {
        Window window = parent instanceof Window w ? w
                : parent != null ? SwingUtilities.getWindowAncestor(parent) : null;
        persist(window);
        spawnReplacementProcess();
        System.exit(0);
    }

    /** Saves the window's bounds and the session, before this process exits. */
    public static void persist(Window window) {
        if (window instanceof OverlayFrame frame) {
            frame.prepareForApplicationRestart();
        } else if (window instanceof DecoratedOverlayDialog dialog) {
            dialog.prepareForApplicationRestart();
        }
    }

    private static void spawnReplacementProcess() throws IOException {
        Optional<String> command = ProcessHandle.current().info().command();
        if (command.isPresent()) {
            Path exe = Path.of(command.get()).toAbsolutePath().normalize();
            if (Files.isRegularFile(exe)
                    && PACKAGED_EXE_NAME.equalsIgnoreCase(exe.getFileName().toString())) {
                new ProcessBuilder(exe.toString())
                        .directory(exe.getParent() != null ? exe.getParent().toFile() : null)
                        .start();
                return;
            }
        }

        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String javaBinary = os.contains("win") ? "javaw.exe" : "java";
        Path java = Path.of(System.getProperty("java.home"), "bin", javaBinary);
        String classpath = System.getProperty("java.class.path");
        String mainClass = EliteDangerousOverlay.class.getName();
        List<String> line = new ArrayList<>();
        line.add(java.toString());
        line.addAll(withoutDebugger(ManagementFactory.getRuntimeMXBean().getInputArguments()));
        line.addAll(List.of("-cp", classpath, mainClass));
        new ProcessBuilder(line)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
    }

    /** The JVM options to keep: an IDE's debugger waits for a process that it started itself. */
    static List<String> withoutDebugger(List<String> options) {
        return options.stream()
                .filter(o -> !o.startsWith("-agentlib:jdwp") && !o.startsWith("-Xrunjdwp")
                        && !o.startsWith("-Xdebug") && !o.startsWith("-javaagent:"))
                .toList();
    }
}
