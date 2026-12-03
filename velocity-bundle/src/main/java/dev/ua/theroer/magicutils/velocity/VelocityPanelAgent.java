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
import dev.ua.theroer.magicutils.panel.PanelAgentHost;
import dev.ua.theroer.magicutils.panel.PanelAgentService;
import dev.ua.theroer.magicutils.platform.MagicUtilsConsumerRegistry.ConfigPanel;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.function.Supplier;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

/**
 * The LeavePanel agent on Velocity: a {@link PanelAgentHost} (socket open while
 * {@code plugins/MagicUtils/panel-agent.yml} says {@code enabled: true}, the same
 * server-relative path as on Paper and the mod loaders, not this plugin's
 * {@code plugins/magicutils} data directory). Velocity has no main thread: every op
 * runs on the socket's worker.
 */
final class VelocityPanelAgent {
    static final String FLAG_FILE = PanelAgentHost.FLAG_FILE;
    private static final Duration SUGGESTION_WAIT = Duration.ofSeconds(4);

    /** Velocity's CommandManager; typed loosely so a test can stand in a fake tree. */
    private final Object commands;
    private final CommandSource console;
    private final Supplier<List<ConfigPanel>> endpoints;
    private final @Nullable TypeParserRegistry<CommandSource> parsers;
    private final PanelAgentHost host;

    VelocityPanelAgent(CommandManager commands, CommandSource console, Supplier<List<ConfigPanel>> endpoints,
                       @Nullable TypeParserRegistry<CommandSource> parsers, Logger logger) {
        this(Paths.get(""), commands, console, endpoints, parsers, logger);
    }

    VelocityPanelAgent(Path serverDir, Object commands, CommandSource console,
                       Supplier<List<ConfigPanel>> endpoints, @Nullable TypeParserRegistry<CommandSource> parsers,
                       Logger logger) {
        this.commands = commands;
        this.console = console;
        this.endpoints = endpoints;
        this.parsers = parsers;
        this.host = new PanelAgentHost(serverDir, new PanelAgentService(this::sources, this::suggest,
                this::complete), logger::info, logger::warn);
    }

    void start() {
        host.start();
    }

    void stop() {
        host.stop();
    }

    /** Opens or closes the socket to match the flag. */
    void sync() {
        host.sync();
    }

    Path socketPath() {
        return host.socketPath();
    }

    static boolean flagEnabled(List<String> lines) {
        return PanelAgentHost.flagEnabled(lines);
    }

    List<PanelAgentService.ConfigSource> sources() {
        List<PanelAgentService.ConfigSource> out = new ArrayList<>();
        for (ConfigPanel panel : endpoints.get()) {
            PanelAgentService.ConfigSource source = PanelAgentHost.source(host.serverDir(), panel.pluginName(), panel.version(), panel.endpoint());
            if (source != null) {
                out.add(source);
            }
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
