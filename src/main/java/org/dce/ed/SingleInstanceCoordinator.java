package org.dce.ed;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

final class SingleInstanceCoordinator implements AutoCloseable {

    private static final String LOCK_FILE_NAME = "rockhound-instance.lock";
    private static final String PORT_FILE_NAME = "rockhound-instance.port";
    private static final long RETRY_DELAY_MILLIS = 25L;
    /** How often the running instance is asked again to exit. */
    private static final long SIGNAL_INTERVAL_MILLIS = 1_000L;
    /** Longer than {@link EliteDangerousOverlay} lets an instance take to exit. */
    static final long TAKE_OVER_WAIT_MILLIS = 15_000L;
    private static final int ACTIVATION_READ_TIMEOUT_MILLIS = 500;

    /** What another process may ask of the running instance: one byte on its loopback port. */
    enum Request {
        /** Come to the front; sent by versions that did not replace a running instance. */
        ACTIVATE(1),
        /** Exit: a new instance is taking over. */
        EXIT(2),
        /** Start a replacement, which then takes over. */
        RESTART(3);

        final int code;

        Request(int code) {
            this.code = code;
        }
    }

    private final Path portFile;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private final ServerSocket serverSocket;
    private final Thread listenerThread;
    private final AtomicBoolean closed = new AtomicBoolean();

    private SingleInstanceCoordinator(
            Path portFile,
            FileChannel lockChannel,
            FileLock lock,
            ServerSocket serverSocket,
            Consumer<Request> handler) throws IOException {
        this.portFile = portFile;
        this.lockChannel = lockChannel;
        this.lock = lock;
        this.serverSocket = serverSocket;

        writePortFile(portFile, serverSocket.getLocalPort());
        listenerThread = Thread.ofPlatform()
                .daemon()
                .name("rockhound-instance-activation")
                .start(() -> listenForRequests(handler));
    }

    /**
     * Becomes the one running instance. One that runs already is asked to exit; empty when it has not done so
     * within {@code waitMillis}.
     */
    static Optional<SingleInstanceCoordinator> takeOver(Path directory, Consumer<Request> handler, long waitMillis)
            throws IOException {
        Files.createDirectories(directory);
        Path lockFile = directory.resolve(LOCK_FILE_NAME);
        Path portFile = directory.resolve(PORT_FILE_NAME);
        long start = System.nanoTime();
        long nextSignal = 0L;

        while (true) {
            long elapsed = (System.nanoTime() - start) / 1_000_000L;
            FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            FileLock acquiredLock = null;
            try {
                acquiredLock = channel.tryLock();
            } catch (OverlappingFileLockException ignored) {
                // A coordinator in this JVM already owns it.
            }

            if (acquiredLock != null) {
                return Optional.of(startPrimary(portFile, channel, acquiredLock, handler));
            }
            channel.close();

            if (elapsed >= waitMillis) {
                return Optional.empty();
            }
            if (elapsed >= nextSignal) {
                try {
                    signal(portFile, Request.EXIT);
                    nextSignal = elapsed + SIGNAL_INTERVAL_MILLIS;
                } catch (IOException e) {
                    // It is only starting, or already closing: ask again, or find the lock free.
                }
            }

            try {
                Thread.sleep(RETRY_DELAY_MILLIS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while contacting the running RockHound instance", interrupted);
            }
        }
    }

    /** Asks the running instance to come to the front, for when it did not exit. */
    static void activateRunning(Path directory) throws IOException {
        signal(directory.resolve(PORT_FILE_NAME), Request.ACTIVATE);
    }

    private static SingleInstanceCoordinator startPrimary(
            Path portFile,
            FileChannel channel,
            FileLock acquiredLock,
            Consumer<Request> handler) throws IOException {
        ServerSocket server = null;
        try {
            server = new ServerSocket();
            server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            return new SingleInstanceCoordinator(portFile, channel, acquiredLock, server, handler);
        } catch (IOException | RuntimeException e) {
            closeAfterStartupFailure(server, acquiredLock, channel, e);
            throw e;
        }
    }

    private static void closeAfterStartupFailure(
            ServerSocket server, FileLock acquiredLock, FileChannel channel, Exception failure) {
        try {
            if (server != null) {
                server.close();
            }
        } catch (IOException closeFailure) {
            failure.addSuppressed(closeFailure);
        }
        try {
            acquiredLock.release();
        } catch (IOException closeFailure) {
            failure.addSuppressed(closeFailure);
        }
        try {
            channel.close();
        } catch (IOException closeFailure) {
            failure.addSuppressed(closeFailure);
        }
    }

    boolean isPrimaryInstance() {
        return lock.isValid();
    }

    private static void writePortFile(Path portFile, int port) throws IOException {
        Path temporary = portFile.resolveSibling(PORT_FILE_NAME + ".tmp");
        Files.writeString(temporary, Integer.toString(port), StandardCharsets.US_ASCII);
        try {
            Files.move(temporary, portFile,
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException atomicMoveFailure) {
            Files.move(temporary, portFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void signal(Path portFile, Request request) throws IOException {
        final int port;
        try {
            port = Integer.parseInt(Files.readString(portFile, StandardCharsets.US_ASCII).trim());
        } catch (NumberFormatException e) {
            throw new IOException("Invalid RockHound activation port", e);
        }
        if (port < 1 || port > 65535) {
            throw new IOException("Invalid RockHound activation port: " + port);
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 250);
            socket.getOutputStream().write(request.code);
        }
    }

    private void listenForRequests(Consumer<Request> handler) {
        while (!serverSocket.isClosed()) {
            try (Socket socket = serverSocket.accept()) {
                socket.setSoTimeout(ACTIVATION_READ_TIMEOUT_MILLIS);
                int code = socket.getInputStream().read();
                for (Request request : Request.values()) {
                    if (request.code == code) {
                        handler.accept(request);
                    }
                }
            } catch (SocketTimeoutException ignored) {
                // Reject clients that connect without completing the one-byte protocol.
            } catch (IOException e) {
                if (!serverSocket.isClosed()) {
                    System.err.println("[RockHound] Instance activation listener failed: " + e.getMessage());
                }
            } catch (RuntimeException | LinkageError e) {
                // LinkageError: the classes were rebuilt under a running instance. Keep listening.
                System.err.println("[RockHound] Instance activation handler failed: " + e);
            }
        }
    }

    @Override
    public void close() throws IOException {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        IOException failure = null;
        try {
            serverSocket.close();
        } catch (IOException e) {
            failure = e;
        }
        try {
            listenerThread.join(ACTIVATION_READ_TIMEOUT_MILLIS + 250L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            IOException interrupted = new IOException("Interrupted while stopping the activation listener", e);
            if (failure == null) {
                failure = interrupted;
            } else {
                failure.addSuppressed(interrupted);
            }
        }
        try {
            Files.deleteIfExists(portFile);
        } catch (IOException e) {
            if (failure == null) {
                failure = e;
            } else {
                failure.addSuppressed(e);
            }
        }
        try {
            lock.release();
        } catch (IOException e) {
            if (failure == null) {
                failure = e;
            } else {
                failure.addSuppressed(e);
            }
        }
        try {
            lockChannel.close();
        } catch (IOException e) {
            if (failure == null) {
                failure = e;
            } else {
                failure.addSuppressed(e);
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
