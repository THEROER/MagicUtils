package dev.ua.theroer.magicutils.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.ua.theroer.magicutils.config.annotations.ConfigFile;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiFunction;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * What a LeavePanel agent reads from one {@link ConfigManager}: the files it registered,
 * the schema of each and the {@code @Suggest} sources of its fields, and a reload.
 *
 * <p>Only JDK types cross this boundary (strings, lists, maps, booleans), because the
 * agent runs in the MagicUtils bundle while the manager may live in a consumer plugin's
 * classloader or in a relocated copy of MagicUtils. Ops:
 * <ul>
 *   <li>{@code files}: {@code {"configDir": <absolute path the files are relative to>,
 *       "files": [{"file": <config-dir-relative path>,
 *       "schema": <the jar's config schema item for the file, JSON text> | null,
 *       "suggest": {<key segments as List<String>>: [<@Suggest source>, ...]}}]}}</li>
 *   <li>{@code reload} {@code {"file": <config-dir-relative path>}}: {@code {"found": bool,
 *       "diagnostics": [<line>, ...]}}, empty diagnostics = every instance reloaded</li>
 * </ul>
 * Anything else answers {@code {"unsupported": true}}.
 */
final class ConfigPanelEndpoint implements BiFunction<String, Map<String, Object>, Map<String, Object>> {
    /** Where the MagicUtils annotation processor writes one document per module of a jar. */
    static final String SCHEMA_DIRECTORY = "META-INF/magicutils/config-schema/";
    /** The single document of jars built before {@link #SCHEMA_DIRECTORY}. */
    static final String SCHEMA_RESOURCE = "META-INF/magicutils/config-schema.json";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ConfigManager manager;
    private final ConfigFieldMapper fieldMapper;

    ConfigPanelEndpoint(ConfigManager manager, ConfigFieldMapper fieldMapper) {
        this.manager = manager;
        this.fieldMapper = fieldMapper;
    }

    @Override
    public Map<String, Object> apply(String op, Map<String, Object> args) {
        Map<String, Object> out = new LinkedHashMap<>();
        if ("files".equals(op)) {
            out.put("configDir", manager.configDir().toAbsolutePath().normalize().toString());
            out.put("files", files());
        } else if ("reload".equals(op)) {
            Object file = args == null ? null : args.get("file");
            List<String> diagnostics = file instanceof String path ? manager.reloadFileReporting(path) : null;
            out.put("found", diagnostics != null);
            out.put("diagnostics", diagnostics == null ? List.of() : List.copyOf(diagnostics));
        } else {
            out.put("unsupported", true);
        }
        return out;
    }

    private List<Map<String, Object>> files() {
        Map<String, Map<String, Object>> byFile = new TreeMap<>();
        for (ConfigEntry<?> entry : manager.entriesSnapshot()) {
            Class<?> configClass = entry.key.configClass;
            Map<String, Object> file = byFile.computeIfAbsent(entry.metadata.getFilePath(), path -> {
                Map<String, Object> created = new LinkedHashMap<>();
                created.put("file", path);
                created.put("schema", null);
                created.put("suggest", new LinkedHashMap<List<String>, List<String>>());
                return created;
            });
            if (file.get("schema") == null) {
                file.put("schema", schemaItem(configClass));
            }
            @SuppressWarnings("unchecked")
            Map<List<String>, List<String>> suggest = (Map<List<String>, List<String>>) file.get("suggest");
            fieldMapper.visitValueFields(configClass, "", (path, field) -> {
                List<String> sources = suggestSources(field);
                if (!sources.isEmpty()) {
                    suggest.put(List.of(path.split("\\.", -1)), sources);
                }
            });
        }
        return new ArrayList<>(byFile.values());
    }

    /**
     * The {@code value()} of an annotation named {@code Suggest} on the field. Matched by
     * simple name, not class, so a consumer's relocated copy of MagicUtils' annotation
     * counts too.
     */
    static List<String> suggestSources(Field field) {
        for (Annotation annotation : field.getAnnotations()) {
            if (!"Suggest".equals(annotation.annotationType().getSimpleName())) {
                continue;
            }
            try {
                Method value = annotation.annotationType().getMethod("value");
                Object sources = value.invoke(annotation);
                if (sources instanceof String[] array) {
                    return List.copyOf(Arrays.asList(array));
                }
            } catch (ReflectiveOperationException ignored) {
                // Not MagicUtils' @Suggest.
            }
        }
        return List.of();
    }

    /**
     * The {@code files[]} item of the class's jar schema whose {@code file} is the class's
     * declared {@code @ConfigFile} path, as JSON text; null when the jar has none.
     *
     * <p>The class's own jar (or classes directory) is read first, every document in it:
     * one per module under {@link #SCHEMA_DIRECTORY} (a fat jar shading several modules
     * holds several) and the single {@link #SCHEMA_RESOURCE} of jars built before. Items
     * of the file from several documents are merged; a key declared by two of them leaves
     * the file without a schema rather than picking one. Only when the own jar has none is
     * a {@link #SCHEMA_RESOURCE} elsewhere on the classloader asked (a plugin classloader
     * also sees its parent's resources, where another plugin may declare a file of the
     * same name).
     */
    static String schemaItem(Class<?> configClass) {
        ConfigFile configFile = configClass.getAnnotation(ConfigFile.class);
        ClassLoader loader = configClass.getClassLoader();
        if (configFile == null || loader == null) {
            return null;
        }
        try {
            String file = configFile.value();
            String location = codeSource(configClass);
            List<JsonNode> own = new ArrayList<>();
            for (JsonNode document : ownDocuments(configClass)) {
                own.addAll(items(document, file));
            }
            if (!own.isEmpty()) {
                ObjectNode merged = merge(own);
                return merged == null ? null : JSON.writeValueAsString(merged);
            }
            Enumeration<URL> resources = loader.getResources(SCHEMA_RESOURCE);
            while (resources.hasMoreElements()) {
                URL url = resources.nextElement();
                if (location != null && url.toString().contains(location)) {
                    continue;
                }
                List<JsonNode> found;
                try (InputStream in = url.openStream()) {
                    found = items(JSON.readTree(in), file);
                }
                if (!found.isEmpty()) {
                    return JSON.writeValueAsString(found.get(0));
                }
            }
        } catch (Exception ignored) {
            // An unreadable schema is no schema.
        }
        return null;
    }

    private static List<JsonNode> items(JsonNode document, String file) {
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode item : document.path("files")) {
            if (file.equals(item.path("file").asText(null))) {
                out.add(item);
            }
        }
        return out;
    }

    /** One item with every entry of {@code items}, sorted by path; null when a path repeats. */
    static ObjectNode merge(List<JsonNode> items) {
        if (items.size() == 1) {
            return (ObjectNode) items.get(0);
        }
        Map<String, JsonNode> byPath = new TreeMap<>();
        for (JsonNode item : items) {
            for (JsonNode entry : item.path("entries")) {
                if (byPath.putIfAbsent(entry.path("path").toString(), entry) != null) {
                    return null;
                }
            }
        }
        ObjectNode merged = ((ObjectNode) items.get(0)).deepCopy();
        ArrayNode entries = merged.putArray("entries");
        // Sorted as the processor sorts: by the path's segments.
        List<JsonNode> sorted = new ArrayList<>(byPath.values());
        sorted.sort((a, b) -> comparePaths(a.path("path"), b.path("path")));
        entries.addAll(sorted);
        return merged;
    }

    private static int comparePaths(JsonNode a, JsonNode b) {
        for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
            int c = a.get(i).asText().compareTo(b.get(i).asText());
            if (c != 0) {
                return c;
            }
        }
        return Integer.compare(a.size(), b.size());
    }

    /** Every schema document in the class's own jar or classes directory. */
    private static List<JsonNode> ownDocuments(Class<?> type) throws Exception {
        List<JsonNode> out = new ArrayList<>();
        Path root = codeSourcePath(type);
        if (root == null) {
            return out;
        }
        if (Files.isDirectory(root)) {
            Path dir = root.resolve(SCHEMA_DIRECTORY);
            if (Files.isDirectory(dir)) {
                try (Stream<Path> list = Files.list(dir)) {
                    for (Path p : (Iterable<Path>) list.sorted()::iterator) {
                        if (p.getFileName().toString().endsWith(".json")) {
                            out.add(JSON.readTree(p.toFile()));
                        }
                    }
                }
            }
            Path legacy = root.resolve(SCHEMA_RESOURCE);
            if (Files.isRegularFile(legacy)) {
                out.add(JSON.readTree(legacy.toFile()));
            }
        } else if (Files.isRegularFile(root)) {
            try (JarFile jar = new JarFile(root.toFile())) {
                List<JarEntry> entries = new ArrayList<>();
                for (Enumeration<JarEntry> e = jar.entries(); e.hasMoreElements(); ) {
                    JarEntry entry = e.nextElement();
                    String name = entry.getName();
                    boolean module = name.startsWith(SCHEMA_DIRECTORY) && name.endsWith(".json")
                            && name.indexOf('/', SCHEMA_DIRECTORY.length()) < 0;
                    if (!entry.isDirectory() && (module || name.equals(SCHEMA_RESOURCE))) {
                        entries.add(entry);
                    }
                }
                entries.sort((a, b) -> a.getName().compareTo(b.getName()));
                for (JarEntry entry : entries) {
                    try (InputStream in = jar.getInputStream(entry)) {
                        out.add(JSON.readTree(in));
                    }
                }
            }
        }
        return out;
    }

    private static Path codeSourcePath(Class<?> type) {
        try {
            var source = type.getProtectionDomain().getCodeSource();
            if (source == null || source.getLocation() == null
                    || !"file".equals(source.getLocation().getProtocol())) {
                return null;
            }
            return Path.of(source.getLocation().toURI());
        } catch (Exception e) {
            return null;
        }
    }

    private static String codeSource(Class<?> type) {
        try {
            var source = type.getProtectionDomain().getCodeSource();
            return source == null || source.getLocation() == null ? null : source.getLocation().getPath();
        } catch (SecurityException e) {
            return null;
        }
    }
}
