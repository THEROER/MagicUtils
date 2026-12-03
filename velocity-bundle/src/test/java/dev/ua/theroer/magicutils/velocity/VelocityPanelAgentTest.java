package dev.ua.theroer.magicutils.velocity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.StringRange;
import com.mojang.brigadier.suggestion.Suggestion;
import com.mojang.brigadier.suggestion.Suggestions;
import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.permission.Tristate;
import dev.ua.theroer.magicutils.platform.MagicUtilsConsumerRegistry;
import dev.ua.theroer.magicutils.platform.MagicUtilsConsumerRegistry.ConfigPanel;
import dev.ua.theroer.magicutils.platform.MagicUtilsConsumerRuntimeView;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.helpers.NOPLogger;

class VelocityPanelAgentTest {
    static final CommandSource CONSOLE = (CommandSource) Proxy.newProxyInstance(
            CommandSource.class.getClassLoader(), new Class<?>[] {CommandSource.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getPermissionValue" -> Tristate.TRUE;
                case "hasPermission" -> true;
                case "hashCode" -> 0;
                case "equals" -> proxy == args[0];
                case "toString" -> "console";
                default -> null;
            });

    @TempDir
    Path serverDir;

    /** Stands in for VelocityCommandManager: the same private fields the agent reads. */
    static final class FakeVelocityCommandManager {
        private final CommandDispatcher<CommandSource> dispatcher = new CommandDispatcher<>();
        private final ReadWriteLock lock = new ReentrantReadWriteLock();

        FakeVelocityCommandManager() {
            dispatcher.register(LiteralArgumentBuilder.<CommandSource>literal("glist")
                    .then(LiteralArgumentBuilder.<CommandSource>literal("all"))
                    .then(LiteralArgumentBuilder.<CommandSource>literal("count")));
            dispatcher.register(LiteralArgumentBuilder.<CommandSource>literal("server")
                    .then(RequiredArgumentBuilder.<CommandSource, String>argument("name", StringArgumentType.word())
                    .suggests((context, builder) -> {
                        for (String name : List.of("lobby", "survival")) {
                            if (name.startsWith(builder.getRemainingLowerCase())) {
                                builder.suggest(name);
                            }
                        }
                        return builder.buildFuture();
                    })));
        }
    }

    /** A manager without a reachable tree: only Velocity's suggestion API. */
    public static final class OfferingCommandManager {
        public CompletableFuture<Suggestions> offerBrigadierSuggestions(CommandSource source, String line) {
            int start = line.lastIndexOf(' ') + 1;
            StringRange range = StringRange.between(start, line.length());
            List<Suggestion> list = start == 0 ? List.of(new Suggestion(range, "send"))
                    : List.of(new Suggestion(range, "lobby"));
            return CompletableFuture.completedFuture(new Suggestions(range, list));
        }
    }

    VelocityPanelAgent agent(Object manager, List<ConfigPanel> panels) {
        return new VelocityPanelAgent(serverDir, manager, CONSOLE, () -> panels, null, NOPLogger.NOP_LOGGER);
    }

    static List<String> texts(JsonObject result) {
        List<String> out = new ArrayList<>();
        for (var item : result.getAsJsonArray("items")) {
            out.add(item.getAsJsonObject().get("text").getAsString());
        }
        return out;
    }

    static String kind(JsonObject result, int index) {
        return result.getAsJsonArray("items").get(index).getAsJsonObject().get("kind").getAsString();
    }

    @Test
    void completesByTheProxysBrigadierTree() throws Exception {
        VelocityPanelAgent agent = agent(new FakeVelocityCommandManager(), List.of());

        JsonObject commands = agent.complete("se", 2);
        assertEquals(List.of("server"), texts(commands));
        assertEquals("PANEL_AGENT_COMPLETION_KIND_COMMAND", kind(commands, 0));

        JsonObject literals = agent.complete("glist ", 6);
        assertEquals(List.of("all", "count"), texts(literals));
        assertEquals("PANEL_AGENT_COMPLETION_KIND_LITERAL", kind(literals, 0));
        assertTrue(literals.get("complete").getAsBoolean());

        JsonObject arguments = agent.complete("/server l", 9);
        assertEquals(List.of("lobby"), texts(arguments));
        assertEquals("PANEL_AGENT_COMPLETION_KIND_ARGUMENT", kind(arguments, 0));
        assertEquals(8, arguments.getAsJsonObject("range").get("from").getAsInt());
        assertFalse(arguments.get("complete").getAsBoolean());
    }

    @Test
    void fallsBackToVelocitysSuggestionApi() throws Exception {
        VelocityPanelAgent agent = agent(new OfferingCommandManager(), List.of());

        JsonObject command = agent.complete("/se", 3);
        assertEquals(List.of("send"), texts(command));
        assertEquals("PANEL_AGENT_COMPLETION_KIND_COMMAND", kind(command, 0));
        assertEquals(1, command.getAsJsonObject("range").get("from").getAsInt());

        JsonObject argument = agent.complete("send Steve l", 12);
        assertEquals(List.of("lobby"), texts(argument));
        assertEquals("PANEL_AGENT_COMPLETION_KIND_ARGUMENT", kind(argument, 0));
        assertEquals(11, argument.getAsJsonObject("range").get("from").getAsInt());
        assertFalse(argument.get("complete").getAsBoolean());

        assertEquals(List.of(), texts(agent(new Object(), List.of()).complete("se", 2)));
    }

    @Test
    void servesASamplePluginsSchemaOnlyWhileTheFlagSaysSo() throws Exception {
        Path data = Files.createDirectories(serverDir.resolve("plugins/sample"));
        BiFunction<String, Map<String, Object>, Map<String, Object>> endpoint = (op, args) -> {
            Map<String, Object> out = new LinkedHashMap<>();
            if (op.equals("files")) {
                out.put("configDir", data.toString());
                out.put("files", List.of(Map.of("file", "config.yml",
                        "schema", "{\"file\":\"config.yml\",\"entries\":[{\"path\":[\"motd\"],\"type\":\"string\"}]}")));
            }
            return out;
        };
        MagicUtilsConsumerRegistry.register(new MagicUtilsConsumerRegistry.StaticMeta("Sample", "1.2.3", "sample",
                null, null, List.of(), "velocity", false, null, Instant.now()), view(endpoint));
        try {
            VelocityPanelAgent agent = agent(new FakeVelocityCommandManager(), MagicUtilsConsumerRegistry.configPanels());
            Path flag = serverDir.resolve(VelocityPanelAgent.FLAG_FILE);
            Path socket = agent.socketPath();

            agent.sync();
            assertFalse(Files.exists(socket), "no flag, no socket");

            Files.createDirectories(flag.getParent());
            Files.writeString(flag, "enabled: true\n");
            agent.sync();
            assertTrue(Files.exists(socket));
            JsonObject answer = ask(socket, "{\"id\":4,\"schema\":{}}");
            assertEquals(4, answer.get("id").getAsLong());
            JsonArray files = answer.getAsJsonObject("schema").getAsJsonArray("files");
            assertEquals(1, files.size());
            JsonObject file = files.get(0).getAsJsonObject();
            assertEquals("plugins/sample/config.yml", file.get("path").getAsString());
            assertEquals("Sample", file.get("plugin").getAsString());
            assertEquals("1.2.3", file.get("pluginVersion").getAsString());
            assertTrue(file.get("schemaJson").getAsString().contains("\"motd\""));

            Files.writeString(flag, "enabled: false\n");
            agent.sync();
            assertFalse(Files.exists(socket), "the agent closes when the flag turns off");

            Files.writeString(flag, "enabled: true\n");
            agent.sync();
            assertTrue(Files.exists(socket), "and opens again without a restart");
            agent.stop();
            assertFalse(Files.exists(socket));
        } finally {
            MagicUtilsConsumerRegistry.unregister("Sample");
        }
    }

    @Test
    void theFlagOpensOnlyOnAPlainTopLevelTrue() {
        assertTrue(VelocityPanelAgent.flagEnabled(List.of("# set by LeavePanel", "enabled: true  # consented")));
        assertFalse(VelocityPanelAgent.flagEnabled(List.of("enabled: false")));
        assertFalse(VelocityPanelAgent.flagEnabled(List.of("enabled: yes")));
        assertFalse(VelocityPanelAgent.flagEnabled(List.of("agent:", "  enabled: true")));
        assertFalse(VelocityPanelAgent.flagEnabled(List.of()));
    }

    static JsonObject ask(Path socket, String request) throws Exception {
        try (SocketChannel client = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            client.connect(UnixDomainSocketAddress.of(socket));
            OutputStream out = Channels.newOutputStream(client);
            out.write((request + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            BufferedReader in = new BufferedReader(new InputStreamReader(Channels.newInputStream(client),
                    StandardCharsets.UTF_8));
            return JsonParser.parseString(in.readLine()).getAsJsonObject();
        }
    }

    static MagicUtilsConsumerRuntimeView view(BiFunction<String, Map<String, Object>, Map<String, Object>> endpoint) {
        return new MagicUtilsConsumerRuntimeView() {
            @Override
            public int rootCommandCount() {
                return 0;
            }

            @Override
            public int typedComponentCount() {
                return 0;
            }

            @Override
            public int namedComponentCount() {
                return 0;
            }

            @Override
            public List<String> namedComponentNames() {
                return List.of();
            }

            @Override
            public boolean diagnosticsEnabled() {
                return false;
            }

            @Override
            public boolean closed() {
                return false;
            }

            @Override
            public BiFunction<String, Map<String, Object>, Map<String, Object>> configPanel() {
                return endpoint;
            }
        };
    }
}
