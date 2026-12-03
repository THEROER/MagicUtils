package dev.ua.theroer.magicutils.velocity;

import com.google.gson.JsonObject;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.StringRange;
import com.mojang.brigadier.suggestion.Suggestions;
import com.velocitypowered.api.command.CommandManager;
import com.velocitypowered.api.command.CommandSource;
import dev.ua.theroer.magicutils.commands.TypeParserRegistry;
import dev.ua.theroer.magicutils.panel.BrigadierCompleter;
import dev.ua.theroer.magicutils.panel.PanelAgentException;
import dev.ua.theroer.magicutils.panel.PanelAgentServer;
import dev.ua.theroer.magicutils.panel.PanelAgentService;
import dev.ua.theroer.magicutils.platform.MagicUtilsConsumerRegistry.ConfigPanel;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

/**
 * The LeavePanel agent on Velocity: serves the panel agent socket while
 * {@code plugins/MagicUtils/panel-agent.yml} says {@code enabled: true}. The flag sits
 * at the same server-relative path as on Paper (not in this plugin's
 * {@code plugins/magicutils} data directory), so the platform writes one file for
 * every MagicUtils server. It is re-read every 10 s; turning the agent off or on
 * needs no restart. Velocity has no main thread: every op runs on the socket's worker.
 */
final class VelocityPanelAgent {
    static final String FLAG_FILE = "plugins/MagicUtils/panel-agent.yml";
    private static final Pattern FLAG_LINE =
            Pattern.compile("enabled[ \\t]*:[ \\t]*(true|false|True|False|TRUE|FALSE)[ \\t]*(#.*)?");
    private static final Duration SUGGESTION_WAIT = Duration.ofSeconds(4);

    private final Path serverDir;
    /** Velocity's CommandManager; typed loosely so a test can stand in a fake tree. */
    private final Object commands;
    private final CommandSource console;
    private final Supplier<List<ConfigPanel>> endpoints;
    private final @Nullable TypeParserRegistry<CommandSource> parsers;
    private final Logger logger;
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "MagicUtils-PanelAgent-flag");
        thread.setDaemon(true);
        return thread;
    });
    private @Nullable PanelAgentServer server;

    VelocityPanelAgent(CommandManager commands, CommandSource console, Supplier<List<ConfigPanel>> endpoints,
                       @Nullable TypeParserRegistry<CommandSource> parsers, Logger logger) {
        this(Paths.get(""), commands, console, endpoints, parsers, logger);
    }

    VelocityPanelAgent(Path serverDir, Object commands, CommandSource console,
                       Supplier<List<ConfigPanel>> endpoints, @Nullable TypeParserRegistry<CommandSource> parsers,
                       Logger logger) {
        this.serverDir = serverDir.toAbsolutePath().normalize();
        this.commands = commands;
        this.console = console;
        this.endpoints = endpoints;
        this.parsers = parsers;
        this.logger = logger;
    }

    void start() {
        poller.scheduleWithFixedDelay(this::sync, 0, 10, TimeUnit.SECONDS);
    }

    void stop() {
        poller.shutdownNow();
        close();
    }

    /** Opens or closes the socket to match the flag. */
    synchronized void sync() {
        boolean wanted = enabled();
        if (wanted && server == null) {
            Path socket = socketPath();
            try {
                server = PanelAgentServer.start(socket, new PanelAgentService(this::sources, this::suggest,
                        this::complete), PanelAgentServer.DEFAULT_TIMEOUT, logger::warn);
                logger.info("LeavePanel agent listening on {}", socket);
            } catch (IOException | RuntimeException e) {
                logger.warn("LeavePanel agent could not open {}: {}", socket, e.getMessage());
            }
        } else if (!wanted && server != null) {
            close();
            logger.info("LeavePanel agent stopped");
        }
    }

    Path socketPath() {
        return serverDir.resolve(".magicutils").resolve("panel.sock");
    }

    private boolean enabled() {
        Path flag = serverDir.resolve(FLAG_FILE);
        if (!Files.isRegularFile(flag)) {
            return false;
        }
        try {
            return flagEnabled(Files.readAllLines(flag, StandardCharsets.UTF_8));
        } catch (IOException e) {
            logger.warn("LeavePanel agent flag {} is unreadable: {}", flag, e.getMessage());
            return false;
        }
    }

    /**
     * The flag's top-level {@code enabled} as YAML 1.2 reads a plain boolean. Velocity 3 and 4
     * ship different YAML libraries (Configurate 3 and 4), so the one-key file is read here;
     * anything but a plain {@code true} keeps the agent closed.
     */
    static boolean flagEnabled(List<String> lines) {
        boolean enabled = false;
        for (String line : lines) {
            var match = FLAG_LINE.matcher(line);
            if (match.matches()) {
                enabled = match.group(1).equalsIgnoreCase("true");
            }
        }
        return enabled;
    }

    private synchronized void close() {
        if (server != null) {
            server.close();
            server = null;
        }
    }

    List<PanelAgentService.ConfigSource> sources() {
        List<PanelAgentService.ConfigSource> out = new ArrayList<>();
        for (ConfigPanel panel : endpoints.get()) {
            Object configDir = panel.endpoint().apply("files", Map.of()).get("configDir");
            if (!(configDir instanceof String dir)) {
                continue;
            }
            Path data = serverDir.resolve(dir).toAbsolutePath().normalize();
            // A data folder outside the server directory is out of the panel's reach.
            if (!data.startsWith(serverDir) || data.equals(serverDir)) {
                continue;
            }
            out.add(new PanelAgentService.ConfigSource(panel.pluginName(), panel.version(),
                    serverDir.relativize(data).toString().replace('\\', '/'), panel.endpoint()));
        }
        return out;
    }

    private List<String> suggest(String source, String query) {
        if (parsers == null) {
            return List.of();
        }
        try {
            return parsers.parseSuggestionFiltered(source, query, console);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /**
     * The proxy's own Brigadier dispatcher (VelocityCommandManager's tree, read under its
     * lock), so items carry their kind; where that is out of reach, Velocity's
     * {@code offerBrigadierSuggestions} (words with a range, never {@code complete}).
     */
    JsonObject complete(String line, int cursor) throws PanelAgentException {
        Tree tree = Tree.of(commands);
        if (tree != null) {
            Lock lock = tree.lock();
            if (lock == null) {
                return BrigadierCompleter.complete(tree.dispatcher(), console, line, cursor, SUGGESTION_WAIT);
            }
            lock.lock();
            try {
                return BrigadierCompleter.complete(tree.dispatcher(), console, line, cursor, SUGGESTION_WAIT);
            } finally {
                lock.unlock();
            }
        }
        return BrigadierCompleter.fromSuggestions(offered(BrigadierCompleter.textBefore(line, cursor)), line, cursor);
    }

    @SuppressWarnings("unchecked")
    private Suggestions offered(String text) throws PanelAgentException {
        CompletableFuture<Suggestions> future;
        try {
            Method offer = commands.getClass().getMethod("offerBrigadierSuggestions", CommandSource.class, String.class);
            future = (CompletableFuture<Suggestions>) offer.invoke(commands, console, text);
        } catch (ReflectiveOperationException | ClassCastException e) {
            // A Velocity without the suggestion API: nothing to offer.
            return new Suggestions(StringRange.at(text.length()), List.of());
        }
        try {
            return future.get(SUGGESTION_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new PanelAgentException(PanelAgentException.TIMEOUT, "suggestion providers did not finish");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PanelAgentException(PanelAgentException.TIMEOUT, "interrupted");
        } catch (ExecutionException e) {
            throw new PanelAgentException(PanelAgentException.INTERNAL, String.valueOf(e.getCause()));
        }
    }

    /** The dispatcher a Velocity command manager keeps, with the lock its readers take. */
    private record Tree(CommandDispatcher<CommandSource> dispatcher, @Nullable Lock lock) {
        @SuppressWarnings("unchecked")
        static @Nullable Tree of(Object manager) {
            try {
                Object dispatcher = field(manager, "dispatcher");
                if (!(dispatcher instanceof CommandDispatcher<?> found)) {
                    return null;
                }
                Object lock = field(manager, "lock");
                return new Tree((CommandDispatcher<CommandSource>) found,
                        lock instanceof ReadWriteLock rw ? rw.readLock() : null);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                return null;
            }
        }

        private static @Nullable Object field(Object owner, String name) throws ReflectiveOperationException {
            for (Class<?> type = owner.getClass(); type != null; type = type.getSuperclass()) {
                try {
                    Field field = type.getDeclaredField(name);
                    field.setAccessible(true);
                    return field.get(owner);
                } catch (NoSuchFieldException ignored) {
                    // Declared higher up, if anywhere.
                }
            }
            return null;
        }
    }
}
