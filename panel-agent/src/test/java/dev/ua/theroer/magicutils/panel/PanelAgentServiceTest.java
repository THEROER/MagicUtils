package dev.ua.theroer.magicutils.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PanelAgentServiceTest {
    static final String SCHEMA = "{\"file\":\"config.yml\",\"entries\":["
            + "{\"path\":[\"spawn\",\"radius\"],\"type\":\"int\",\"constraints\":{\"min\":1,\"max\":64,\"origin\":\"plugin\"},\"category\":\"general\"},"
            + "{\"path\":[\"mode\"],\"type\":\"enum\",\"constraints\":{\"enum\":[\"SURVIVAL\",\"CREATIVE\"],\"origin\":\"plugin\"},\"category\":\"general\"},"
            + "{\"path\":[\"pvp\"],\"type\":\"bool\",\"category\":\"general\",\"required\":true},"
            + "{\"path\":[\"names\"],\"type\":\"list<string>\",\"category\":\"general\"}]}";

    final List<String> reloaded = new ArrayList<>();

    Map<String, Object> endpoint(String op, Map<String, Object> args) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (op.equals("files")) {
            Map<String, Object> file = new LinkedHashMap<>();
            file.put("file", "config.yml");
            file.put("schema", SCHEMA);
            file.put("suggest", Map.of(List.of("world"), List.of("@worlds")));
            out.put("files", List.of(file));
        } else if (op.equals("reload")) {
            reloaded.add((String) args.get("file"));
            out.put("found", true);
            out.put("diagnostics", reloaded.size() > 1 ? List.of("Config: bad yaml") : List.of());
        }
        return out;
    }

    PanelAgentService service() {
        return new PanelAgentService(
                () -> List.of(new PanelAgentService.ConfigSource("Demo", "1.2", "plugins/Demo", this::endpoint)),
                (source, query) -> source.equals("@worlds") ? List.of("world", "world_nether", "lobby") : List.of(),
                null);
    }

    static JsonObject json(String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }

    @Test
    void schemaListsRegisteredFilesWithTheirJarSchema() throws Exception {
        JsonObject all = service().handle("schema", json("{}"));
        JsonObject file = all.getAsJsonArray("files").get(0).getAsJsonObject();
        assertEquals("plugins/Demo/config.yml", file.get("path").getAsString());
        assertEquals("Demo", file.get("plugin").getAsString());
        assertEquals("1.2", file.get("pluginVersion").getAsString());
        assertEquals(SCHEMA, file.get("schemaJson").getAsString());

        PanelAgentException missing = assertThrows(PanelAgentException.class,
                () -> service().handle("schema", json("{\"file\":\"plugins/Demo/other.yml\"}")));
        assertEquals(PanelAgentException.NOT_FOUND, missing.code());
        PanelAgentException escape = assertThrows(PanelAgentException.class,
                () -> service().handle("schema", json("{\"file\":\"plugins/Demo/../../etc/passwd\"}")));
        assertEquals(PanelAgentException.INVALID, escape.code());
    }

    @Test
    void suggestOffersEnumBoolAndSuggestSources() throws Exception {
        assertEquals("[\"CREATIVE\"]", service().handle("suggest",
                json("{\"file\":\"plugins/Demo/config.yml\",\"path\":[\"mode\"],\"query\":\"c\"}")).get("values").toString());
        assertEquals("[\"true\",\"false\"]", service().handle("suggest",
                json("{\"file\":\"plugins/Demo/config.yml\",\"path\":[\"pvp\"]}")).get("values").toString());
        assertEquals("[\"world\",\"world_nether\"]", service().handle("suggest",
                json("{\"file\":\"plugins/Demo/config.yml\",\"path\":[\"world\"],\"query\":\"W\"}")).get("values").toString());
        assertEquals(PanelAgentException.NOT_FOUND, assertThrows(PanelAgentException.class, () -> service().handle(
                "suggest", json("{\"file\":\"plugins/Demo/config.yml\",\"path\":[\"nope\"]}"))).code());
    }

    @Test
    void validateAppliesTypeRangeEnumAndRequired() throws Exception {
        String file = "\"file\":\"plugins/Demo/config.yml\"";
        assertTrue(service().handle("validate", json("{" + file + ",\"path\":[\"spawn\",\"radius\"],\"value\":16}"))
                .get("ok").getAsBoolean());
        JsonObject range = service().handle("validate", json("{" + file + ",\"path\":[\"spawn\",\"radius\"],\"value\":65}"));
        assertFalse(range.get("ok").getAsBoolean());
        assertEquals(SchemaValidator.RANGE, range.getAsJsonObject("error").get("kind").getAsString());
        assertEquals(SchemaValidator.TYPE, service().handle("validate",
                json("{" + file + ",\"path\":[\"spawn\",\"radius\"],\"value\":1.5}")).getAsJsonObject("error")
                .get("kind").getAsString());
        assertTrue(service().handle("validate", json("{" + file + ",\"path\":[\"mode\"],\"value\":\"creative\"}"))
                .get("ok").getAsBoolean());
        assertEquals(SchemaValidator.ENUM, service().handle("validate",
                json("{" + file + ",\"path\":[\"mode\"],\"value\":\"HARDCORE\"}")).getAsJsonObject("error")
                .get("kind").getAsString());
        assertEquals(SchemaValidator.REQUIRED, service().handle("validate",
                json("{" + file + ",\"path\":[\"pvp\"],\"value\":null}")).getAsJsonObject("error")
                .get("kind").getAsString());
        assertEquals(SchemaValidator.TYPE, service().handle("validate",
                json("{" + file + ",\"path\":[\"names\"],\"value\":[\"a\",2]}")).getAsJsonObject("error")
                .get("kind").getAsString());
    }

    @Test
    void reloadReportsAppliedThenDiagnostics() throws Exception {
        PanelAgentService service = service();
        JsonObject first = service.handle("reload", json("{\"file\":\"plugins/Demo/config.yml\"}"));
        assertTrue(first.get("applied").getAsBoolean());
        assertNull(first.get("diagnostics"));
        JsonObject second = service.handle("reload", json("{\"file\":\"plugins/Demo/config.yml\"}"));
        assertFalse(second.get("applied").getAsBoolean());
        assertEquals("[\"Config: bad yaml\"]", second.get("diagnostics").toString());
        assertEquals(List.of("config.yml", "config.yml"), reloaded);
    }

    @Test
    void completeWithoutADispatcherIsNotSupported() {
        assertEquals(PanelAgentException.NOT_SUPPORTED, assertThrows(PanelAgentException.class,
                () -> service().handle("complete", json("{\"line\":\"say\",\"cursor\":3}"))).code());
    }
}
