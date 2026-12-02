package dev.ua.theroer.magicutils.panel;

import static com.mojang.brigadier.arguments.IntegerArgumentType.integer;
import static com.mojang.brigadier.builder.LiteralArgumentBuilder.literal;
import static com.mojang.brigadier.builder.RequiredArgumentBuilder.argument;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.CommandDispatcher;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PanelAgentServerTest {
    @TempDir
    Path server;

    static JsonObject json(String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }

    @Test
    void protocolNamesTheOpOrSaysWhyNot() {
        PanelAgentProtocol.Request ok = PanelAgentProtocol.parse("{\"id\":7,\"reload\":{\"file\":\"a\"}}");
        assertEquals(7, ok.id());
        assertEquals("reload", ok.op());
        assertEquals(PanelAgentException.INVALID, PanelAgentProtocol.parse("{\"id\":1}").error().code());
        assertEquals(PanelAgentException.INVALID, PanelAgentProtocol.parse("not json").error().code());
        assertEquals(PanelAgentException.NOT_SUPPORTED,
                PanelAgentProtocol.parse("{\"id\":2,\"teleport\":{}}").error().code());
        assertEquals("{\"id\":3,\"error\":{\"code\":\"PANEL_AGENT_ERROR_CODE_NOT_FOUND\",\"message\":\"x\"}}",
                PanelAgentProtocol.error(3, new PanelAgentException(PanelAgentException.NOT_FOUND, "x")));
    }

    @Test
    void servesPipelinedRequestsAnswersSlowOnesWithTimeoutAndKeepsTheSocketPrivate() throws Exception {
        Path socket = server.resolve(".magicutils/panel.sock");
        PanelAgentHandler handler = (op, request) -> {
            if (request.has("file") && request.get("file").getAsString().equals("slow")) {
                try {
                    Thread.sleep(2_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            JsonObject result = new JsonObject();
            result.addProperty("applied", true);
            return result;
        };
        try (PanelAgentServer agent = PanelAgentServer.start(socket, handler, Duration.ofMillis(300), msg -> { });
             SocketChannel client = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(socket)));
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(socket.getParent())));
            client.connect(UnixDomainSocketAddress.of(agent.socket()));
            OutputStream out = Channels.newOutputStream(client);
            BufferedReader in = new BufferedReader(new InputStreamReader(Channels.newInputStream(client),
                    StandardCharsets.UTF_8));
            out.write(("{\"id\":1,\"reload\":{\"file\":\"slow\"}}\n{\"id\":2,\"reload\":{\"file\":\"fast\"}}\n"
                    + "{\"id\":3}\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            Map<Long, JsonObject> answers = new HashMap<>();
            for (int i = 0; i < 3; i++) {
                JsonObject answer = json(in.readLine());
                answers.put(answer.get("id").getAsLong(), answer);
            }
            assertTrue(answers.get(2L).getAsJsonObject("reload").get("applied").getAsBoolean());
            assertEquals(PanelAgentException.TIMEOUT,
                    answers.get(1L).getAsJsonObject("error").get("code").getAsString());
            assertEquals(PanelAgentException.INVALID,
                    answers.get(3L).getAsJsonObject("error").get("code").getAsString());
        }
        assertFalse(Files.exists(socket));
    }

    @Test
    void anOversizedLineClosesTheConnection() throws Exception {
        Path socket = server.resolve(".magicutils/panel.sock");
        try (PanelAgentServer agent = PanelAgentServer.start(socket, (op, r) -> new JsonObject(),
                Duration.ofSeconds(1), msg -> { });
             SocketChannel client = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            client.connect(UnixDomainSocketAddress.of(agent.socket()));
            OutputStream out = Channels.newOutputStream(client);
            byte[] chunk = new byte[64 * 1024];
            java.util.Arrays.fill(chunk, (byte) 'x');
            try {
                for (int i = 0; i < 20; i++) {
                    out.write(chunk);
                }
                out.flush();
            } catch (IOException closedWhileWriting) {
                // The agent hung up mid-line: also a pass.
            }
            assertEquals(-1, Channels.newInputStream(client).read());
        }
    }

    @Test
    void brigadierCompletesWithRangeKindsAndClosedness() throws Exception {
        CommandDispatcher<Object> dispatcher = new CommandDispatcher<>();
        dispatcher.register(literal("time").then(literal("set").then(argument("ticks", integer())))
                .then(literal("add")));
        dispatcher.register(literal("tell"));

        JsonObject roots = BrigadierCompleter.complete(dispatcher, new Object(), "/t", 2, Duration.ofSeconds(1));
        assertEquals("{\"from\":1,\"to\":2}", roots.get("range").toString());
        assertEquals("PANEL_AGENT_COMPLETION_KIND_COMMAND",
                roots.getAsJsonArray("items").get(0).getAsJsonObject().get("kind").getAsString());
        assertEquals(2, roots.getAsJsonArray("items").size());
        assertTrue(roots.get("complete").getAsBoolean());

        JsonObject sub = BrigadierCompleter.complete(dispatcher, new Object(), "time s rest", 6, Duration.ofSeconds(1));
        assertEquals("{\"from\":5,\"to\":6}", sub.get("range").toString());
        JsonObject set = sub.getAsJsonArray("items").get(0).getAsJsonObject();
        assertEquals("set", set.get("text").getAsString());
        assertEquals("PANEL_AGENT_COMPLETION_KIND_LITERAL", set.get("kind").getAsString());

        JsonObject free = BrigadierCompleter.complete(dispatcher, new Object(), "time set ", 9, Duration.ofSeconds(1));
        assertFalse(free.get("complete").getAsBoolean());
        assertEquals("{\"from\":9,\"to\":9}", free.get("range").toString());
    }
}
