package dev.ua.theroer.magicutils.panel;

import com.mojang.brigadier.CommandDispatcher;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.jetbrains.annotations.Nullable;

/**
 * Keeps the panel agent socket ({@code <server dir>/.magicutils/panel.sock}) open exactly
 * while {@code <server dir>/plugins/MagicUtils/panel-agent.yml} says {@code enabled: true}.
 * LeavePanel writes that one path on every MagicUtils server (Velocity and the mod
 * loaders too, which have no {@code plugins/} of their own); the flag is re-read every
 * 10 s, so turning the agent off or on needs no restart. Platform-free: the platform
 * glue supplies the handler.
 */
public final class PanelAgentHost {
    /** The flag, relative to the server directory. */
    public static final String FLAG_FILE = "plugins/MagicUtils/panel-agent.yml";
    /** How often the flag is re-read. */
    public static final Duration FLAG_POLL = Duration.ofSeconds(10);
    private static final Duration MAIN_THREAD_WAIT = Duration.ofMillis(4_500);
    private static final Duration SUGGESTION_WAIT = Duration.ofSeconds(4);
    private static final Pattern FLAG_LINE =
            Pattern.compile("enabled[ \\t]*:[ \\t]*(true|false|True|False|TRUE|FALSE)[ \\t]*(#.*)?");

    private final Path serverDir;
    private final PanelAgentHandler handler;
    private final Consumer<String> info;
    private final Consumer<String> warn;
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "MagicUtils-PanelAgent-flag");
        thread.setDaemon(true);
        return thread;
    });
    private @Nullable PanelAgentServer server;

    /**
     * @param serverDir the server's working directory
     * @param handler answers the socket's ops
     * @param info where lifecycle lines go
     * @param warn where failures go
     */
    public PanelAgentHost(Path serverDir, PanelAgentHandler handler, Consumer<String> info, Consumer<String> warn) {
        this.serverDir = serverDir.toAbsolutePath().normalize();
        this.handler = handler;
        this.info = info;
        this.warn = warn;
    }

    /** The server directory, absolute. */
    public Path serverDir() {
        return serverDir;
    }

    /** {@code <server dir>/.magicutils/panel.sock}. */
    public Path socketPath() {
        return serverDir.resolve(".magicutils").resolve("panel.sock");
    }

    /** Starts polling the flag (the first read is immediate). */
    public void start() {
        poller.scheduleWithFixedDelay(this::sync, 0, FLAG_POLL.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Stops polling and closes the socket. */
    public void stop() {
        poller.shutdownNow();
        close();
    }

    /** Opens or closes the socket to match the flag. */
    public synchronized void sync() {
        boolean wanted = enabled();
        if (wanted && server == null) {
            Path socket = socketPath();
            try {
                server = PanelAgentServer.start(socket, handler, PanelAgentServer.DEFAULT_TIMEOUT, warn);
                info.accept("LeavePanel agent listening on " + socket);
            } catch (IOException | RuntimeException e) {
                warn.accept("LeavePanel agent could not open " + socket + ": " + e.getMessage());
            }
        } else if (!wanted && server != null) {
            close();
            info.accept("LeavePanel agent stopped");
        }
    }

    private synchronized void close() {
        if (server != null) {
            server.close();
            server = null;
        }
    }

    private boolean enabled() {
        Path flag = serverDir.resolve(FLAG_FILE);
        if (!Files.isRegularFile(flag)) {
            return false;
        }
        try {
            return flagEnabled(Files.readAllLines(flag, StandardCharsets.UTF_8));
        } catch (IOException e) {
            warn.accept("LeavePanel agent flag " + flag + " is unreadable: " + e.getMessage());
            return false;
        }
    }

    /**
     * The flag's top-level {@code enabled} as YAML 1.2 reads a plain boolean, without a
     * YAML library (each platform ships a different one, or none); anything but a plain
     * {@code true} keeps the agent closed.
     *
     * @param lines the flag file
     * @return whether the agent should listen
     */
    public static boolean flagEnabled(List<String> lines) {
        boolean enabled = false;
        for (String line : lines) {
            var match = FLAG_LINE.matcher(line);
            if (match.matches()) {
                enabled = match.group(1).equalsIgnoreCase("true");
            }
        }
        return enabled;
    }

    /**
     * One config manager as the service sees it, or null when it has no data folder or
     * the folder is not inside the server directory (out of the panel's reach).
     *
     * @param serverDir the server directory
     * @param plugin the plugin's or mod's name
     * @param version its version
     * @param endpoint its ConfigManager#panelEndpoint
     * @return the source, or null
     */
    public static PanelAgentService.@Nullable ConfigSource source(Path serverDir, String plugin, String version,
            BiFunction<String, Map<String, Object>, Map<String, Object>> endpoint) {
        Path root = serverDir.toAbsolutePath().normalize();
        Object configDir = endpoint.apply("files", Map.of()).get("configDir");
        if (!(configDir instanceof String dir)) {
            return null;
        }
        Path data = root.resolve(dir).toAbsolutePath().normalize();
        if (!data.startsWith(root) || data.equals(root)) {
            return null;
        }
        return new PanelAgentService.ConfigSource(plugin, version,
                root.relativize(data).toString().replace('\\', '/'), endpoint);
    }

    /** A MagicUtils suggestion parser registry, as {@code TypeParserRegistry::parseSuggestionFiltered}. */
    @FunctionalInterface
    public interface Suggester<S> {
        /**
         * @param source the {@code @Suggest} source
         * @param query what the person typed so far
         * @param sender the command source the parsers see
         * @return values, best first
         */
        List<String> suggest(String source, String query, S sender);
    }

    /**
     * The agent of a server with one main thread and a Brigadier dispatcher (Fabric,
     * NeoForge): {@code complete} walks {@code dispatcher} as {@code console}, and both
     * {@code complete} and {@code suggest} run on {@code serverThread}.
     *
     * @param serverDir the server's working directory
     * @param serverThread the server's main thread (a MinecraftServer is one)
     * @param dispatcher the server's command dispatcher, read on {@code serverThread}
     * @param console the server's own command source, made on {@code serverThread}
     * @param sources the MagicUtils config managers now running
     * @param suggester the suggestion parsers, or null without commands
     * @param info where lifecycle lines go
     * @param warn where failures go
     * @param <S> the command source type
     * @return the host, not started
     */
    public static <S> PanelAgentHost onServerThread(Path serverDir, Executor serverThread,
            Supplier<? extends CommandDispatcher<S>> dispatcher, Supplier<? extends S> console,
            Supplier<List<PanelAgentService.ConfigSource>> sources, @Nullable Suggester<S> suggester,
            Consumer<String> info, Consumer<String> warn) {
        PanelAgentService.SuggestionResolver resolver = (source, query) -> {
            if (suggester == null) {
                return List.of();
            }
            try {
                return callOn(serverThread, () -> suggester.suggest(source, query, console.get()), MAIN_THREAD_WAIT);
            } catch (PanelAgentException | RuntimeException e) {
                return List.of();
            }
        };
        PanelAgentService.CommandCompleter completer = (line, cursor) -> callOn(serverThread,
                () -> BrigadierCompleter.complete(dispatcher.get(), console.get(), line, cursor, SUGGESTION_WAIT),
                MAIN_THREAD_WAIT);
        return new PanelAgentHost(serverDir, new PanelAgentService(sources, resolver, completer), info, warn);
    }

    /** Work that answers an op and may fail as the protocol says. */
    @FunctionalInterface
    public interface Call<T> {
        /**
         * @return the answer
         * @throws PanelAgentException when the op fails
         */
        T call() throws PanelAgentException;
    }

    /**
     * Runs {@code call} on {@code thread} (a server's main thread) and waits for it.
     *
     * @param thread the executor that owns the state {@code call} reads
     * @param call the work
     * @param wait how long the socket's worker waits
     * @param <T> the answer type
     * @return the answer
     * @throws PanelAgentException TIMEOUT when the thread does not answer in time, or the call's own
     */
    public static <T> T callOn(Executor thread, Call<T> call, Duration wait) throws PanelAgentException {
        CompletableFuture<T> future;
        try {
            future = CompletableFuture.supplyAsync(() -> {
                try {
                    return call.call();
                } catch (PanelAgentException e) {
                    throw new CompletionException(e);
                }
            }, thread);
        } catch (RejectedExecutionException e) {
            throw new PanelAgentException(PanelAgentException.TIMEOUT, "the server is not running tasks");
        }
        try {
            return future.get(wait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new PanelAgentException(PanelAgentException.TIMEOUT, "the server's main thread did not answer");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PanelAgentException(PanelAgentException.TIMEOUT, "interrupted");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() instanceof CompletionException wrapped ? wrapped.getCause() : e.getCause();
            if (cause instanceof PanelAgentException agent) {
                throw agent;
            }
            throw new PanelAgentException(PanelAgentException.INTERNAL, String.valueOf(cause));
        }
    }
}
