package dev.ua.theroer.magicutils.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

class ConfigPanelEndpointSchemaTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode item(String... paths) throws Exception {
        StringBuilder entries = new StringBuilder();
        for (String p : paths) {
            if (entries.length() > 0) {
                entries.append(',');
            }
            entries.append("{\"path\":[\"").append(p.replace(".", "\",\"")).append("\"],\"type\":\"int\"}");
        }
        return JSON.readTree("{\"file\":\"config.yml\",\"format\":\"yaml\",\"entries\":[" + entries + "]}");
    }

    @Test
    void itemsOfOneFileFromTwoModulesMerge() throws Exception {
        JsonNode merged = ConfigPanelEndpoint.merge(List.of(item("b", "z.y"), item("a", "z")));
        assertEquals("config.yml", merged.path("file").asText());
        assertEquals("[[\"a\"],[\"b\"],[\"z\"],[\"z\",\"y\"]]",
                JSON.writeValueAsString(merged.path("entries").findValues("path")));
    }

    @Test
    void aKeyDeclaredTwiceLeavesTheFileWithoutASchema() throws Exception {
        assertNull(ConfigPanelEndpoint.merge(List.of(item("a", "b"), item("b"))));
    }
}
