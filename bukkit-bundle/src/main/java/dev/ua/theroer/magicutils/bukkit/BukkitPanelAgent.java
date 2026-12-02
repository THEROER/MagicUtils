package dev.ua.theroer.magicutils.bukkit;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.CommandDispatcher;
import dev.ua.theroer.magicutils.commands.TypeParserRegistry;
import dev.ua.theroer.magicutils.panel.BrigadierCompleter;
import dev.ua.theroer.magicutils.panel.PanelAgentException;
import dev.ua.theroer.magicutils.panel.PanelAgentServer;
import dev.ua.theroer.magicutils.panel.PanelAgentService;
import dev.ua.theroer.magicutils.platform.Platform;
import dev.ua.theroer.magicutils.platform.Tasks;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

/**
 * The LeavePanel agent on Paper/Bukkit: serves the panel agent socket while
 * {@code plugins/MagicUtils/panel-agent.yml} says {@code enabled: true}. LeavePanel
 * writes that file only for a server whose owner consented; without it nothing opens.
 * The flag is re-read every 10 s, so turning the agent off or on needs no restart.
 */
final class BukkitPanelAgent {
    static final String FLAG_FILE = "panel-agent.yml";
    private static final Duration MAIN_THREAD_WAIT = Duration.ofMillis(4_500);
    private static final Duration SUGGESTION_WAIT = Duration.ofSeconds(4);

    private final Plugin plugin;
    private final Platform platform;
    private final Supplier<List<Map.Entry<Plugin, BiFunction<String, Map<String, Object>, Map<String, Object>>>>> endpoints;
    private final @Nullable TypeParserRegistry<CommandSender> parsers;
    private final Path serverDir = Paths.get("").toAbsolutePath().normalize();
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "MagicUtils-PanelAgent-flag");
        thread.setDaemon(true);
        return thread;
    });
    private @Nullable PanelAgentServer server;

    BukkitPanelAgent(Plugin plugin, Platform platform,
                     Supplier<List<Map.Entry<Plugin, BiFunction<String, Map<String, Object>, Map<String, Object>>>>> endpoints,
                     @Nullable TypeParserRegistry<CommandSender> parsers) {
        this.plugin = plugin;
        this.platform = platform;
        this.endpoints = endpoints;
        this.parsers = parsers;
    }

    void start() {
        poller.scheduleWithFixedDelay(this::sync, 0, 10, TimeUnit.SECONDS);
    }

    void stop() {
        poller.shutdownNow();
        close();
    }

    private synchronized void sync() {
        boolean wanted = enabled();
        if (wanted && server == null) {
            Path socket = serverDir.resolve(".magicutils").resolve("panel.sock");
            try {
                server = PanelAgentServer.start(socket, new PanelAgentService(this::sources, this::suggest,
                        this::complete), PanelAgentServer.DEFAULT_TIMEOUT, message -> plugin.getLogger().warning(message));
                plugin.getLogger().info("LeavePanel agent listening on " + socket);
            } catch (IOException | RuntimeException e) {
                plugin.getLogger().warning("LeavePanel agent could not open " + socket + ": " + e.getMessage());
            }
        } else if (!wanted && server != null) {
            close();
            plugin.getLogger().info("LeavePanel agent stopped");
        }
    }

    private boolean enabled() {
        File flag = new File(plugin.getDataFolder(), FLAG_FILE);
        return flag.isFile() && YamlConfiguration.loadConfiguration(flag).getBoolean("enabled", false);
    }

    private synchronized void close() {
        if (server != null) {
            server.close();
            server = null;
        }
    }

    private List<PanelAgentService.ConfigSource> sources() {
        List<PanelAgentService.ConfigSource> out = new ArrayList<>();
        for (var registration : endpoints.get()) {
            Plugin owner = registration.getKey();
            var endpoint = registration.getValue();
            Object configDir = endpoint.apply("files", Map.of()).get("configDir");
            if (!(configDir instanceof String dir)) {
                continue;
            }
            Path data = Paths.get(dir).toAbsolutePath().normalize();
            // A data folder outside the server directory is out of the panel's reach.
            if (!data.startsWith(serverDir) || data.equals(serverDir)) {
                continue;
            }
            out.add(new PanelAgentService.ConfigSource(owner.getName(), owner.getPluginMeta().getVersion(),
                    serverDir.relativize(data).toString().replace('\\', '/'), endpoint));
        }
        return out;
    }

    private List<String> suggest(String source, String query) {
        if (parsers == null) {
            return List.of();
        }
        try {
            return Tasks.callOnMain(platform, () -> parsers.parseSuggestionFiltered(source, query, Bukkit.getConsoleSender()))
                    .get(SUGGESTION_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            return List.of();
        }
    }

    private JsonObject complete(String line, int cursor) throws PanelAgentException {
        try {
            return Tasks.callOnMain(platform, () -> {
                try {
                    return completeOnMain(line, cursor);
                } catch (PanelAgentException e) {
                    throw new CompletionException(e);
                }
            }).get(MAIN_THREAD_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new PanelAgentException(PanelAgentException.TIMEOUT, "the server's main thread did not answer");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PanelAgentException(PanelAgentException.TIMEOUT, "interrupted");
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause() instanceof CompletionException wrapped ? wrapped.getCause() : e.getCause();
            if (cause instanceof PanelAgentException agent) {
                throw agent;
            }
            throw new PanelAgentException(PanelAgentException.INTERNAL, String.valueOf(cause));
        }
    }

    /**
     * The server's own Brigadier dispatcher, reached through the Mojang-mapped server
     * (Paper 1.20.5+); on an older, reobfuscated server the Bukkit command map's tab
     * completion answers instead (words only, never {@code complete}).
     */
    @SuppressWarnings("unchecked")
    private JsonObject completeOnMain(String line, int cursor) throws PanelAgentException {
        try {
            Object craftServer = Bukkit.getServer();
            Object minecraft = craftServer.getClass().getMethod("getServer").invoke(craftServer);
            Object commands = minecraft.getClass().getMethod("getCommands").invoke(minecraft);
            CommandDispatcher<Object> dispatcher =
                    (CommandDispatcher<Object>) commands.getClass().getMethod("getDispatcher").invoke(commands);
            Object source = minecraft.getClass().getMethod("createCommandSourceStack").invoke(minecraft);
            return BrigadierCompleter.complete(dispatcher, source, line, cursor, SUGGESTION_WAIT);
        } catch (ReflectiveOperationException | ClassCastException | LinkageError e) {
            return commandMapComplete(line, cursor);
        }
    }

    private static JsonObject commandMapComplete(String line, int cursor) {
        int offset = line.startsWith("/") ? 1 : 0;
        int at = Math.max(offset, Math.min(cursor, line.length()));
        int from = line.lastIndexOf(' ', at - 1) + 1;
        from = Math.max(from, offset);
        int to = line.indexOf(' ', at);
        to = to < 0 ? line.length() : to;
        List<String> words = Bukkit.getCommandMap().tabComplete(Bukkit.getConsoleSender(), line.substring(offset, at));
        JsonArray items = new JsonArray();
        if (words != null) {
            for (String word : words) {
                if (items.size() == BrigadierCompleter.MAX_ITEMS) {
                    break;
                }
                JsonObject item = new JsonObject();
                item.addProperty("text", word);
                item.addProperty("kind", from == offset ? "PANEL_AGENT_COMPLETION_KIND_COMMAND"
                        : "PANEL_AGENT_COMPLETION_KIND_ARGUMENT");
                items.add(item);
            }
        }
        JsonObject range = new JsonObject();
        range.addProperty("from", from);
        range.addProperty("to", to);
        JsonObject result = new JsonObject();
        result.add("range", range);
        result.add("items", items);
        result.addProperty("complete", false);
        return result;
    }
}
