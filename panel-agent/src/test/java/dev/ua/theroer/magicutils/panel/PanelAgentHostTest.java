package dev.ua.theroer.magicutils.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The host Fabric and NeoForge run: a mod server, its main thread and its dispatcher, faked. */
class PanelAgentHostTest {
    private static final String SERVER_THREAD = "Server thread";

    @TempDir
    Path serverDir;

    private final ExecutorService serverThread = Executors.newSingleThreadExecutor(r -> new Thread(r, SERVER_THREAD));
    private final List<String> threadsSeen = new ArrayList<>();

    @AfterEach
    void stopServerThread() {
        serverThread.shutdownNow();
    }

    private PanelAgentHost modHost(List<PanelAgentService.ConfigSource> sources) {
        CommandDispatcher<String> dispatcher = new CommandDispatcher<>();
        dispatcher.register(LiteralArgumentBuilder.<String>literal("time").then(LiteralArgumentBuilder.<String>literal("set"))
                .then(LiteralArgumentBuilder.<String>literal("add")));
        dispatcher.register(LiteralArgumentBuilder.<String>literal("tell"));
        return PanelAgentHost.onServerThread(serverDir, serverThread,
                () -> {
                    threadsSeen.add(Thread.currentThread().getName());
                    return dispatcher;
                },
                () -> "console",
                () -> sources,
                (source, query, sender) -> {
                    threadsSeen.add(Thread.currentThread().getName());
                    return List.of(query + "@" + source + "@" + sender);
                },
                msg -> { }, msg -> { });
    }

    private static JsonObject ask(Path socket, String request) throws Exception {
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

    @Test
    void completesByTheServersDispatcherOnItsMainThread() throws Exception {
        PanelAgentHost host = modHost(List.of());
        Path flag = serverDir.resolve(PanelAgentHost.FLAG_FILE);
        Files.createDirectories(flag.getParent());
        Files.writeString(flag, "enabled: true\n");
        host.sync();
        try {
            JsonObject answer = ask(host.socketPath(), "{\"id\":1,\"complete\":{\"line\":\"/time \",\"cursor\":6}}")
                    .getAsJsonObject("complete");
            JsonArray items = answer.getAsJsonArray("items");
            assertEquals(2, items.size());
            assertEquals("add", items.get(0).getAsJsonObject().get("text").getAsString());
            assertEquals("PANEL_AGENT_COMPLETION_KIND_LITERAL", items.get(0).getAsJsonObject().get("kind").getAsString());
            assertTrue(answer.get("complete").getAsBoolean());
            assertEquals(List.of(SERVER_THREAD), threadsSeen);
        } finally {
            host.stop();
        }
        assertFalse(Files.exists(host.socketPath()));
    }

    @Test
    void theFlagAtTheOneServerRelativePathTogglesTheSocketWithoutARestart() throws Exception {
        Path data = Files.createDirectories(serverDir.resolve("config/sample"));
        BiFunction<String, Map<String, Object>, Map<String, Object>> endpoint = (op, args) -> {
            Map<String, Object> out = new LinkedHashMap<>();
            if (op.equals("files")) {
                out.put("configDir", data.toString());
                out.put("files", List.of(Map.of("file", "sample.toml",
                        "schema", "{\"file\":\"sample.toml\",\"entries\":[{\"path\":[\"motd\"],\"type\":\"string\"}]}")));
            }
            return out;
        };
        PanelAgentService.ConfigSource source = PanelAgentHost.source(serverDir, "Sample", "1.2.3", endpoint);
        assertEquals("config/sample", source.dataDir());
        PanelAgentHost host = modHost(List.of(source));
        Path flag = serverDir.resolve("plugins/MagicUtils/panel-agent.yml");
        Path socket = serverDir.resolve(".magicutils/panel.sock");
        assertEquals(socket, host.socketPath());

        host.sync();
        assertFalse(Files.exists(socket), "no flag, no socket");

        Files.createDirectories(flag.getParent());
        Files.writeString(flag, "enabled: true\n");
        host.sync();
        assertTrue(Files.exists(socket));
        JsonObject file = ask(socket, "{\"id\":2,\"schema\":{}}").getAsJsonObject("schema")
                .getAsJsonArray("files").get(0).getAsJsonObject();
        assertEquals("config/sample/sample.toml", file.get("path").getAsString());
        assertEquals("Sample", file.get("plugin").getAsString());

        Files.writeString(flag, "enabled: false\n");
        host.sync();
        assertFalse(Files.exists(socket), "the agent closes when the flag turns off");

        Files.writeString(flag, "enabled: true\n");
        host.sync();
        assertTrue(Files.exists(socket), "and opens again");
        host.stop();
        assertFalse(Files.exists(socket));
    }

    @Test
    void suggestRunsTheParsersOnTheMainThread() throws Exception {
        Path data = Files.createDirectories(serverDir.resolve("config/sample"));
        BiFunction<String, Map<String, Object>, Map<String, Object>> endpoint = (op, args) -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("configDir", data.toString());
            out.put("files", List.of(Map.of("file", "sample.toml",
                    "schema", "{\"file\":\"sample.toml\",\"entries\":[{\"path\":[\"world\"],\"type\":\"string\"}]}",
                    "suggest", Map.of(List.of("world"), List.of("@worlds")))));
            return out;
        };
        PanelAgentHost host = modHost(List.of(PanelAgentHost.source(serverDir, "Sample", "1", endpoint)));
        Path flag = serverDir.resolve(PanelAgentHost.FLAG_FILE);
        Files.createDirectories(flag.getParent());
        Files.writeString(flag, "enabled: true\n");
        host.sync();
        try {
            JsonObject answer = ask(host.socketPath(), "{\"id\":3,\"suggest\":{\"file\":\"config/sample/sample.toml\","
                    + "\"path\":[\"world\"],\"query\":\"ov\"}}");
            assertEquals("[\"ov@@worlds@console\"]", answer.getAsJsonObject("suggest").get("values").toString());
            assertEquals(List.of(SERVER_THREAD), threadsSeen);
        } finally {
            host.stop();
        }
    }

    @Test
    void aStuckMainThreadAnswersTimeout() {
        PanelAgentException timeout = assertThrows(PanelAgentException.class,
                () -> PanelAgentHost.callOn(r -> { }, () -> "never", Duration.ofMillis(100)));
        assertEquals(PanelAgentException.TIMEOUT, timeout.code());
        PanelAgentException own = assertThrows(PanelAgentException.class, () -> PanelAgentHost.callOn(serverThread,
                () -> {
                    throw new PanelAgentException(PanelAgentException.NOT_FOUND, "x");
                }, Duration.ofSeconds(1)));
        assertEquals(PanelAgentException.NOT_FOUND, own.code());
    }

    @Test
    void sourcesOutsideTheServerDirectoryAreOutOfReach() {
        assertNull(PanelAgentHost.source(serverDir, "Out", "1", (op, args) -> Map.of("configDir", "/elsewhere")));
        assertNull(PanelAgentHost.source(serverDir, "Root", "1", (op, args) -> Map.of("configDir", ".")));
        assertNull(PanelAgentHost.source(serverDir, "None", "1", (op, args) -> Map.of()));
        assertEquals("config/x", PanelAgentHost.source(serverDir, "Rel", "1",
                (op, args) -> Map.of("configDir", "config/x")).dataDir());
    }

    @Test
    void theFlagOpensOnlyOnAPlainTopLevelTrue() {
        assertTrue(PanelAgentHost.flagEnabled(List.of("# set by LeavePanel", "enabled: true  # consented")));
        assertFalse(PanelAgentHost.flagEnabled(List.of("enabled: false")));
        assertFalse(PanelAgentHost.flagEnabled(List.of("enabled: yes")));
        assertFalse(PanelAgentHost.flagEnabled(List.of("agent:", "  enabled: true")));
        assertFalse(PanelAgentHost.flagEnabled(List.of()));
    }
}
