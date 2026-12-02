package dev.ua.theroer.magicutils.panel;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.util.List;
import java.util.Map;

/**
 * The line format of agent-contract {@code panel/v1/agent_socket.proto}: one proto3
 * canonical JSON {@code PanelAgentRequest} or {@code PanelAgentResponse} per line.
 * The op of a request is the one oneof member present; its name is the JSON key
 * ({@code schema}, {@code suggest}, {@code validate}, {@code reload}, {@code complete}).
 */
public final class PanelAgentProtocol {
    /** Longest line either side sends, newline excluded. */
    public static final int MAX_LINE = 1 << 20;
    /** The ops of {@code PanelAgentRequest.op}, by JSON name. */
    public static final List<String> OPS = List.of("schema", "suggest", "validate", "reload", "complete");

    private static final Gson GSON = new Gson();

    private PanelAgentProtocol() {
    }

    /**
     * One parsed request line.
     *
     * @param id the request id (0 when the line had none)
     * @param op the op's JSON name, or null when the line is unusable
     * @param body the op message
     * @param error why the line is unusable: the error to answer instead
     */
    public record Request(long id, String op, JsonObject body, PanelAgentException error) {
    }

    /**
     * Parses one request line. Never throws: an unusable line comes back with
     * {@code error} set (INVALID for bad JSON or no op, NOT_SUPPORTED for an op this
     * version does not know).
     *
     * @param line the line without its newline
     * @return the request
     */
    public static Request parse(String line) {
        JsonObject root;
        try {
            JsonElement parsed = JsonParser.parseString(line);
            if (!parsed.isJsonObject()) {
                return invalid(0, "a request is a JSON object");
            }
            root = parsed.getAsJsonObject();
        } catch (JsonParseException e) {
            return invalid(0, "malformed JSON");
        }
        long id = 0;
        JsonElement idElement = root.get("id");
        if (idElement != null && idElement.isJsonPrimitive()) {
            try {
                id = Long.parseLong(idElement.getAsString());
            } catch (NumberFormatException e) {
                return invalid(0, "id is not an integer");
            }
        }
        String op = null;
        String unknown = null;
        for (Map.Entry<String, JsonElement> member : root.entrySet()) {
            String key = member.getKey();
            if ("id".equals(key)) {
                continue;
            }
            if (OPS.contains(key)) {
                if (op != null) {
                    return invalid(id, "more than one op");
                }
                op = key;
            } else {
                unknown = key;
            }
        }
        if (op == null) {
            if (unknown != null) {
                return new Request(id, null, null,
                        new PanelAgentException(PanelAgentException.NOT_SUPPORTED, "unknown op " + unknown));
            }
            return invalid(id, "no op");
        }
        JsonElement body = root.get(op);
        if (!body.isJsonObject()) {
            return invalid(id, op + " is not an object");
        }
        return new Request(id, op, body.getAsJsonObject(), null);
    }

    private static Request invalid(long id, String message) {
        return new Request(id, null, null, new PanelAgentException(PanelAgentException.INVALID, message));
    }

    /**
     * A {@code PanelAgentResponse} line carrying a result.
     *
     * @param id the request id
     * @param op the op's JSON name (= the result's)
     * @param result the result message
     * @return the line without its newline
     */
    public static String result(long id, String op, JsonObject result) {
        JsonObject root = new JsonObject();
        root.addProperty("id", id);
        root.add(op, result);
        return GSON.toJson(root);
    }

    /**
     * A {@code PanelAgentResponse} line carrying an error.
     *
     * @param id the request id
     * @param error the error
     * @return the line without its newline
     */
    public static String error(long id, PanelAgentException error) {
        JsonObject err = new JsonObject();
        err.addProperty("code", error.code());
        if (error.getMessage() != null && !error.getMessage().isEmpty()) {
            err.addProperty("message", error.getMessage());
        }
        JsonObject root = new JsonObject();
        root.addProperty("id", id);
        root.add("error", err);
        return GSON.toJson(root);
    }
}
