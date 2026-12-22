package org.dce.ed;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.dce.ed.SingleInstanceCoordinator.Request;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SingleInstanceCoordinatorTest {

    private static final long WAIT = 5_000L;

    private static SingleInstanceCoordinator start(Path directory, Consumer<Request> handler) throws IOException {
        return SingleInstanceCoordinator.takeOver(directory, handler, WAIT).orElseThrow();
    }

    @Test
    void aNewLaunchMakesTheRunningInstanceExit_andTakesOver(@TempDir Path directory) throws Exception {
        List<Request> requests = new CopyOnWriteArrayList<>();
        AtomicReference<SingleInstanceCoordinator> first = new AtomicReference<>();
        first.set(start(directory, request -> {
            requests.add(request);
            Thread.ofPlatform().start(() -> { // as the application does: it exits on another thread
                try {
                    first.get().close();
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            });
        }));

        try (SingleInstanceCoordinator second = start(directory, r -> { })) {
            assertTrue(second.isPrimaryInstance());
            assertFalse(first.get().isPrimaryInstance());
            assertEquals(List.of(Request.EXIT), requests);
        }
    }

    @Test
    void anInstanceThatDoesNotExitIsLeftRunning_andCanBeShown(@TempDir Path directory) throws Exception {
        List<Request> requests = new CopyOnWriteArrayList<>();
        CountDownLatch shown = new CountDownLatch(1);
        try (SingleInstanceCoordinator first = start(directory, r -> {
            requests.add(r);
            if (r == Request.ACTIVATE) {
                shown.countDown();
            }
        })) {
            assertTrue(SingleInstanceCoordinator.takeOver(directory, r -> { }, 200L).isEmpty());
            SingleInstanceCoordinator.activateRunning(directory);
            assertTrue(shown.await(2, TimeUnit.SECONDS));
            assertTrue(first.isPrimaryInstance());
            assertEquals(List.of(Request.EXIT, Request.ACTIVATE), requests);
        }
    }

    @Test
    void aRestartCanBeAskedForByAnyLocalProcess(@TempDir Path directory) throws Exception {
        CountDownLatch restarted = new CountDownLatch(1);
        try (SingleInstanceCoordinator first = start(directory, r -> {
            if (r == Request.RESTART) {
                restarted.countDown();
            }
        }); Socket socket = new Socket(InetAddress.getLoopbackAddress(), port(directory))) {
            socket.getOutputStream().write(3);
            assertTrue(restarted.await(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void aClassMissingAfterARebuild_doesNotStopItListening(@TempDir Path directory) throws Exception {
        CountDownLatch askedAgain = new CountDownLatch(2);
        try (SingleInstanceCoordinator first = start(directory, r -> {
            askedAgain.countDown();
            throw new NoClassDefFoundError("rebuilt");
        })) {
            SingleInstanceCoordinator.activateRunning(directory);
            SingleInstanceCoordinator.activateRunning(directory);
            assertTrue(askedAgain.await(2, TimeUnit.SECONDS));
        }
    }

    private static int port(Path directory) throws IOException {
        return Integer.parseInt(Files.readString(
                directory.resolve("rockhound-instance.port"), StandardCharsets.US_ASCII).trim());
    }

    @Test
    void closingTheExistingInstanceAllowsANewLaunch(@TempDir Path directory) throws Exception {
        SingleInstanceCoordinator first = start(directory, r -> { });
        first.close();

        try (SingleInstanceCoordinator replacement = start(directory, r -> { })) {
            assertTrue(replacement.isPrimaryInstance());
        }
    }

    @Test
    void staleActivationDataDoesNotPreventAFirstLaunch(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("rockhound-instance.port"), "1");

        try (SingleInstanceCoordinator coordinator = start(directory, r -> { })) {
            assertTrue(coordinator.isPrimaryInstance());
        }
    }

    @Test
    void stalledLocalConnectionDoesNotBlockLaterActivation(@TempDir Path directory) throws Exception {
        CountDownLatch activated = new CountDownLatch(1);

        try (SingleInstanceCoordinator first = start(directory, r -> activated.countDown());
                Socket stalledClient = new Socket()) {
            int port = Integer.parseInt(Files.readString(
                    directory.resolve("rockhound-instance.port"), StandardCharsets.US_ASCII).trim());
            stalledClient.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
            Thread.sleep(100L);

            SingleInstanceCoordinator.activateRunning(directory);

            assertTrue(activated.await(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void corruptPortDataProducesAControlledFailureWhileTheLockIsOwned(@TempDir Path directory) throws Exception {
        try (SingleInstanceCoordinator first = start(directory, r -> { })) {
            Files.writeString(directory.resolve("rockhound-instance.port"), "99999");

            assertTrue(SingleInstanceCoordinator.takeOver(directory, r -> { }, 200L).isEmpty());
            assertThrows(IOException.class, () -> SingleInstanceCoordinator.activateRunning(directory));
        }
    }

    @Test
    void separateProcessSignalsPrimaryAndCrashReleasesOwnership(@TempDir Path directory) throws Exception {
        Path activationMarker = directory.resolve("activated");
        Path primaryOutput = directory.resolve("primary.out");
        Process primary = startHelperProcess(directory, activationMarker, "primary", primaryOutput);

        try {
            awaitFileText(primaryOutput, "READY");

            Path secondaryOutput = directory.resolve("secondary.out");
            Process secondary = startHelperProcess(directory, activationMarker, "secondary", secondaryOutput);
            assertTrue(secondary.waitFor(5, TimeUnit.SECONDS));
            assertEquals(0, secondary.exitValue());
            awaitFileText(secondaryOutput, "SECONDARY");
            awaitFileText(activationMarker, "ACTIVATED");
        } finally {
            primary.destroyForcibly();
            assertTrue(primary.waitFor(5, TimeUnit.SECONDS));
        }

        Path replacementOutput = directory.resolve("replacement.out");
        Process replacement = startHelperProcess(directory, activationMarker, "primary", replacementOutput);
        try {
            awaitFileText(replacementOutput, "READY");
        } finally {
            replacement.destroyForcibly();
            assertTrue(replacement.waitFor(5, TimeUnit.SECONDS));
        }
    }

    private static Process startHelperProcess(
            Path directory, Path activationMarker, String mode, Path output) throws Exception {
        String javaExecutable = Path.of(
                System.getProperty("java.home"), "bin", isWindows() ? "java.exe" : "java").toString();
        String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        return new ProcessBuilder(
                javaExecutable,
                "-cp",
                classPath,
                ProcessMain.class.getName(),
                directory.toString(),
                activationMarker.toString(),
                mode,
                output.toString()).start();
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").startsWith("Windows");
    }

    private static void awaitFileText(Path file, String expectedText) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (Files.exists(file) && Files.readString(file).contains(expectedText)) {
                return;
            }
            Thread.sleep(25L);
        }
        String actual = Files.exists(file) ? Files.readString(file) : "<missing>";
        throw new AssertionError("Expected " + file + " to contain " + expectedText + ", but was: " + actual);
    }

    public static final class ProcessMain {
        public static void main(String[] args) throws Exception {
            Path directory = Path.of(args[0]);
            Path activationMarker = Path.of(args[1]);
            Path statusFile = Path.of(args[3]);
            if ("secondary".equals(args[2])) {
                Optional<SingleInstanceCoordinator> result = SingleInstanceCoordinator.takeOver(directory,
                        r -> { }, 1_000L);
                Files.writeString(statusFile, result.isEmpty() ? "SECONDARY" : "PRIMARY");
                if (result.isPresent()) {
                    result.get().close();
                }
                return;
            }

            try (SingleInstanceCoordinator ignored = start(directory, r -> {
                try {
                    Files.writeString(activationMarker, "ACTIVATED");
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            })) {
                Files.writeString(statusFile, "READY");
                Thread.sleep(TimeUnit.MINUTES.toMillis(1));
            }
        }
    }
}
