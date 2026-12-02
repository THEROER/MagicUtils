package dev.ua.theroer.magicutils.panel;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import org.jetbrains.annotations.Nullable;

/**
 * The five ops of the panel agent socket over the config managers of the server's
 * MagicUtils plugins (each reached through its JDK-typed config bridge,
 * ConfigManager#panelEndpoint), the plugins' suggestion parsers and the server's
 * command dispatcher. Platform-free: the platform glue supplies the three.
 */
public final class PanelAgentService implements PanelAgentHandler {
    /** Most values a suggest answer holds. */
    public static final int MAX_VALUES = 200;

    /**
     * One plugin's config manager.
     *
     * @param plugin the plugin's name (its data folder's name)
     * @param version the plugin's version
     * @param dataDir the data folder relative to the server directory, '/'-separated
     *                ({@code plugins/<plugin>})
     * @param endpoint the manager's panel endpoint
     */
    public record ConfigSource(String plugin, String version, String dataDir,
                               BiFunction<String, Map<String, Object>, Map<String, Object>> endpoint) {
    }

    /** Resolves one {@code @Suggest} source (e.g. {@code @worlds}) to values. */
    @FunctionalInterface
    public interface SuggestionResolver {
        /**
         * @param source the source as written in {@code @Suggest}
         * @param query what the person typed so far
         * @return values, best first
         */
        List<String> resolve(String source, String query);
    }

    /** Completes a console line by the server's own command dispatcher. */
    @FunctionalInterface
    public interface CommandCompleter {
        /**
         * @param line the console line
         * @param cursor UTF-16 index into the line
         * @return a {@code PanelAgentCompleteResult}, canonical JSON
         * @throws PanelAgentException when the server cannot answer
         */
        JsonObject complete(String line, int cursor) throws PanelAgentException;
    }

    private final Supplier<List<ConfigSource>> sources;
    private final SuggestionResolver resolver;
    private final @Nullable CommandCompleter completer;

    /**
     * @param sources the MagicUtils config managers now running
     * @param resolver resolves {@code @Suggest} sources
     * @param completer the command completer, or null where the platform has none
     */
    public PanelAgentService(Supplier<List<ConfigSource>> sources, SuggestionResolver resolver,
                             @Nullable CommandCompleter completer) {
        this.sources = sources;
        this.resolver = resolver;
        this.completer = completer;
    }

    @Override
    public JsonObject handle(String op, JsonObject request) throws PanelAgentException {
        switch (op) {
            case "schema":
                return schema(string(request, "file"));
            case "suggest":
                return suggest(locate(string(request, "file")), path(request), string(request, "query"));
            case "validate":
                return validate(locate(string(request, "file")), path(request), request.get("value"));
            case "reload":
                return reload(string(request, "file"));
            case "complete":
                if (completer == null) {
                    throw new PanelAgentException(PanelAgentException.NOT_SUPPORTED,
                            "this server has no command dispatcher to complete with");
                }
                return completer.complete(string(request, "line"), (int) Math.min(Integer.MAX_VALUE,
                        Math.max(0, request.has("cursor") ? request.get("cursor").getAsLong() : 0)));
            default:
                throw new PanelAgentException(PanelAgentException.NOT_SUPPORTED, "unknown op " + op);
        }
    }

    /** A registered file: its source and its record from the endpoint's {@code files}. */
    private record Located(ConfigSource source, String path, Map<String, Object> file) {
        @Nullable JsonObject entry(List<String> key) {
            Object schema = file.get("schema");
            if (!(schema instanceof String text)) {
                return null;
            }
            JsonElement entries = JsonParser.parseString(text).getAsJsonObject().get("entries");
            if (entries == null || !entries.isJsonArray()) {
                return null;
            }
            for (JsonElement entry : entries.getAsJsonArray()) {
                if (entry.isJsonObject() && key.equals(strings(entry.getAsJsonObject().get("path")))) {
                    return entry.getAsJsonObject();
                }
            }
            return null;
        }

        List<String> suggestSources(List<String> key) {
            Object suggest = file.get("suggest");
            if (suggest instanceof Map<?, ?> map && map.get(key) instanceof List<?> list) {
                List<String> out = new ArrayList<>();
                for (Object item : list) {
                    out.add(String.valueOf(item));
                }
                return out;
            }
            return List.of();
        }
    }

    private JsonObject schema(String file) throws PanelAgentException {
        if (!file.isEmpty()) {
            checkPath(file);
        }
        Map<String, JsonObject> byPath = new TreeMap<>();
        for (ConfigSource source : sources.get()) {
            for (Map<String, Object> registered : files(source)) {
                String path = source.dataDir() + "/" + registered.get("file");
                if (!file.isEmpty() && !file.equals(path)) {
                    continue;
                }
                JsonObject out = new JsonObject();
                out.addProperty("path", path);
                out.addProperty("plugin", source.plugin());
                out.addProperty("pluginVersion", source.version());
                if (registered.get("schema") instanceof String schema) {
                    out.addProperty("schemaJson", schema);
                }
                byPath.putIfAbsent(path, out);
            }
        }
        if (!file.isEmpty() && byPath.isEmpty()) {
            throw new PanelAgentException(PanelAgentException.NOT_FOUND, file + " is no MagicUtils config file");
        }
        JsonArray files = new JsonArray();
        byPath.values().forEach(files::add);
        JsonObject result = new JsonObject();
        result.add("files", files);
        return result;
    }

    private JsonObject suggest(Located file, List<String> key, String query) throws PanelAgentException {
        JsonObject entry = file.entry(key);
        List<String> sourcesOfKey = file.suggestSources(key);
        if (entry == null && sourcesOfKey.isEmpty()) {
            throw new PanelAgentException(PanelAgentException.NOT_FOUND, "no key " + String.join(".", key)
                    + " in " + file.path());
        }
        Set<String> values = new LinkedHashSet<>();
        if (entry != null) {
            JsonElement constraints = entry.get("constraints");
            if (constraints != null && constraints.isJsonObject()
                    && constraints.getAsJsonObject().get("enum") instanceof JsonArray allowed) {
                allowed.forEach(value -> values.add(value.getAsString()));
            }
            if (entry.has("type") && "bool".equals(entry.get("type").getAsString())) {
                values.add("true");
                values.add("false");
            }
        }
        for (String source : sourcesOfKey) {
            values.addAll(resolver.resolve(source, query));
        }
        String prefix = query.toLowerCase(Locale.ROOT);
        JsonArray out = new JsonArray();
        for (String value : values) {
            if (value != null && value.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                out.add(value);
                if (out.size() == MAX_VALUES) {
                    break;
                }
            }
        }
        JsonObject result = new JsonObject();
        result.add("values", out);
        return result;
    }

    private JsonObject validate(Located file, List<String> key, @Nullable JsonElement value) throws PanelAgentException {
        JsonObject entry = file.entry(key);
        if (entry == null) {
            throw new PanelAgentException(PanelAgentException.NOT_FOUND, "no schema for " + String.join(".", key)
                    + " in " + file.path());
        }
        SchemaValidator.FieldError error = SchemaValidator.check(entry, value);
        JsonObject result = new JsonObject();
        result.addProperty("ok", error == null);
        if (error != null) {
            JsonObject err = new JsonObject();
            err.addProperty("kind", error.kind());
            err.addProperty("message", error.message());
            result.add("error", err);
        }
        return result;
    }

    private JsonObject reload(String file) throws PanelAgentException {
        Located located = locate(file);
        Map<String, Object> answer = located.source().endpoint().apply("reload",
                Map.of("file", String.valueOf(located.file().get("file"))));
        if (!Boolean.TRUE.equals(answer.get("found"))) {
            throw new PanelAgentException(PanelAgentException.NOT_FOUND, file + " is no MagicUtils config file");
        }
        JsonArray diagnostics = new JsonArray();
        if (answer.get("diagnostics") instanceof List<?> lines) {
            lines.forEach(line -> diagnostics.add(String.valueOf(line)));
        }
        JsonObject result = new JsonObject();
        result.addProperty("applied", diagnostics.isEmpty());
        if (!diagnostics.isEmpty()) {
            result.add("diagnostics", diagnostics);
        }
        return result;
    }

    private Located locate(String file) throws PanelAgentException {
        checkPath(file);
        for (ConfigSource source : sources.get()) {
            String prefix = source.dataDir() + "/";
            if (!file.startsWith(prefix)) {
                continue;
            }
            String relative = file.substring(prefix.length());
            for (Map<String, Object> registered : files(source)) {
                if (relative.equals(registered.get("file"))) {
                    return new Located(source, file, registered);
                }
            }
        }
        throw new PanelAgentException(PanelAgentException.NOT_FOUND, file + " is no MagicUtils config file");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> files(ConfigSource source) {
        Object files = source.endpoint().apply("files", Map.of()).get("files");
        return files instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
    }

    private static void checkPath(String file) throws PanelAgentException {
        if (file.isEmpty() || file.startsWith("/") || file.indexOf('\\') >= 0 || file.indexOf('\0') >= 0) {
            throw new PanelAgentException(PanelAgentException.INVALID, "bad path: " + file);
        }
        for (String part : file.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                throw new PanelAgentException(PanelAgentException.INVALID, "bad path: " + file);
            }
        }
    }

    private static List<String> path(JsonObject request) throws PanelAgentException {
        List<String> path = strings(request.get("path"));
        if (path.isEmpty()) {
            throw new PanelAgentException(PanelAgentException.INVALID, "empty key path");
        }
        return path;
    }

    private static List<String> strings(@Nullable JsonElement element) {
        List<String> out = new ArrayList<>();
        if (element != null && element.isJsonArray()) {
            element.getAsJsonArray().forEach(item -> out.add(item.getAsString()));
        }
        return out;
    }

    private static String string(JsonObject request, String name) {
        JsonElement value = request.get(name);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }
}
