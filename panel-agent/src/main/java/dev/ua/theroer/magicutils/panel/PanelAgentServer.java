package dev.ua.theroer.magicutils.panel;

import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * The panel agent socket: a unix stream socket serving {@link PanelAgentProtocol} lines
 * to the LeavePanel executor, its only client.
 *
 * <p>The socket lives in a directory made 0700 and is itself 0600, both owned by the
 * server's user (the process's). Requests may be pipelined and are answered as they
 * finish; each is answered within {@code timeout}, with TIMEOUT if the handler is still
 * busy. A line longer than {@link PanelAgentProtocol#MAX_LINE} closes the connection.
 */
public final class PanelAgentServer implements AutoCloseable {
    /** How long a request may take before it is answered with TIMEOUT. */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);
    private static final int MAX_CONNECTIONS = 4;
    private static final int WORKERS = 4;
    private static final int QUEUE = 64;

    private final Path socket;
    private final PanelAgentHandler handler;
    private final Duration timeout;
    private final Consumer<String> log;
    private final ServerSocketChannel server;
    private final ThreadPoolExecutor workers;
    private final Set<SocketChannel> connections = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    private PanelAgentServer(Path socket, PanelAgentHandler handler, Duration timeout, Consumer<String> log)
            throws IOException {
        this.socket = socket;
        this.handler = handler;
        this.timeout = timeout;
        this.log = log;
        prepare(socket);
        this.server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            server.bind(UnixDomainSocketAddress.of(socket));
            Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-------"));
        } catch (IOException | RuntimeException e) {
            server.close();
            throw e;
        }
        AtomicInteger threads = new AtomicInteger();
        this.workers = new ThreadPoolExecutor(WORKERS, WORKERS, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(QUEUE), r -> daemon(r, "MagicUtils-PanelAgent-" + threads.incrementAndGet()));
        this.workers.allowCoreThreadTimeOut(true);
        daemon(this::acceptLoop, "MagicUtils-PanelAgent-accept").start();
    }

    /**
     * Opens the socket and starts serving.
     *
     * @param socket {@code <server dir>/.magicutils/panel.sock}
     * @param handler answers the ops
     * @param timeout per-request answer deadline
     * @param log where to report connection problems
     * @return the running server
     * @throws IOException when the socket cannot be made
     */
    public static PanelAgentServer start(Path socket, PanelAgentHandler handler, Duration timeout,
                                         Consumer<String> log) throws IOException {
        return new PanelAgentServer(socket, handler, timeout, log);
    }

    /** @return where the socket is */
    public Path socket() {
        return socket;
    }

    private static void prepare(Path socket) throws IOException {
        Path dir = socket.getParent();
        if (Files.isSymbolicLink(dir)) {
            throw new IOException(dir + " is a symlink");
        }
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(dir);
        }
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        if (Files.isDirectory(socket, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(socket + " is a directory");
        }
        // A socket left by a crashed server, or anything else squatting the name.
        Files.deleteIfExists(socket);
    }

    private static Thread daemon(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }

    private void acceptLoop() {
        while (!closed) {
            SocketChannel connection;
            try {
                connection = server.accept();
            } catch (IOException e) {
                if (!closed) {
                    log.accept("panel agent socket stopped accepting: " + e.getMessage());
                }
                return;
            }
            if (connections.size() >= MAX_CONNECTIONS) {
                closeQuietly(connection);
                continue;
            }
            connections.add(connection);
            daemon(() -> serve(connection), "MagicUtils-PanelAgent-conn").start();
        }
    }

    private void serve(SocketChannel connection) {
        ByteBuffer buffer = ByteBuffer.allocate(64 * 1024);
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        try {
            while (!closed && connection.read(buffer) >= 0) {
                buffer.flip();
                while (buffer.hasRemaining()) {
                    byte b = buffer.get();
                    if (b == '\n') {
                        dispatch(connection, line.toString(StandardCharsets.UTF_8));
                        line.reset();
                    } else if (line.size() >= PanelAgentProtocol.MAX_LINE) {
                        log.accept("panel agent: a request line exceeds " + PanelAgentProtocol.MAX_LINE
                                + " bytes; closing the connection");
                        return;
                    } else {
                        line.write(b);
                    }
                }
                buffer.clear();
            }
        } catch (IOException e) {
            if (!closed) {
                log.accept("panel agent connection failed: " + e.getMessage());
            }
        } finally {
            connections.remove(connection);
            closeQuietly(connection);
        }
    }

    private void dispatch(SocketChannel connection, String text) {
        if (text.isBlank()) {
            return;
        }
        PanelAgentProtocol.Request request = PanelAgentProtocol.parse(text);
        if (request.error() != null) {
            send(connection, request.id(), PanelAgentProtocol.error(request.id(), request.error()));
            return;
        }
        CompletableFuture<String> answer;
        try {
            answer = CompletableFuture.supplyAsync(() -> answer(request), workers);
        } catch (RejectedExecutionException e) {
            send(connection, request.id(), PanelAgentProtocol.error(request.id(),
                    new PanelAgentException(PanelAgentException.TIMEOUT, "agent busy")));
            return;
        }
        answer.orTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS).whenComplete((line, failure) -> {
            if (failure != null) {
                String code = failure instanceof TimeoutException ? PanelAgentException.TIMEOUT
                        : PanelAgentException.INTERNAL;
                line = PanelAgentProtocol.error(request.id(), new PanelAgentException(code,
                        code.equals(PanelAgentException.TIMEOUT) ? "no answer within " + timeout.toMillis() + " ms"
                                : String.valueOf(failure.getMessage())));
            }
            send(connection, request.id(), line);
        });
    }

    private String answer(PanelAgentProtocol.Request request) {
        try {
            JsonObject result = handler.handle(request.op(), request.body());
            return PanelAgentProtocol.result(request.id(), request.op(), result);
        } catch (PanelAgentException e) {
            return PanelAgentProtocol.error(request.id(), e);
        } catch (RuntimeException e) {
            return PanelAgentProtocol.error(request.id(), new PanelAgentException(PanelAgentException.INTERNAL,
                    e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "")));
        }
    }

    private void send(SocketChannel connection, long id, String line) {
        byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
        if (bytes.length - 1 > PanelAgentProtocol.MAX_LINE) {
            // An answer the executor would refuse: say so in a line it accepts.
            bytes = (PanelAgentProtocol.error(id, new PanelAgentException(PanelAgentException.INTERNAL,
                    "answer exceeds the line limit")) + "\n").getBytes(StandardCharsets.UTF_8);
        }
        synchronized (connection) {
            try {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    connection.write(buffer);
                }
            } catch (IOException e) {
                closeQuietly(connection);
            }
        }
    }

    private static void closeQuietly(SocketChannel channel) {
        try {
            channel.close();
        } catch (IOException ignored) {
            // Already gone.
        }
    }

    @Override
    public void close() {
        closed = true;
        try {
            server.close();
        } catch (IOException ignored) {
            // Already closed.
        }
        for (SocketChannel connection : connections) {
            closeQuietly(connection);
        }
        connections.clear();
        workers.shutdownNow();
        try {
            Files.deleteIfExists(socket);
        } catch (IOException ignored) {
            // The next start removes it.
        }
    }
}
