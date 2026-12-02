package dev.ua.theroer.magicutils.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ua.theroer.magicutils.config.annotations.ConfigFile;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiFunction;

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
 *       "schema": <the jar's config-schema.json item for the file, JSON text> | null,
 *       "suggest": {<key segments as List<String>>: [<@Suggest source>, ...]}}]}}</li>
 *   <li>{@code reload} {@code {"file": <config-dir-relative path>}}: {@code {"found": bool,
 *       "diagnostics": [<line>, ...]}}, empty diagnostics = every instance reloaded</li>
 * </ul>
 * Anything else answers {@code {"unsupported": true}}.
 */
final class ConfigPanelEndpoint implements BiFunction<String, Map<String, Object>, Map<String, Object>> {
    /** The resource the MagicUtils annotation processor writes into every consumer jar. */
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
     */
    static String schemaItem(Class<?> configClass) {
        ConfigFile configFile = configClass.getAnnotation(ConfigFile.class);
        ClassLoader loader = configClass.getClassLoader();
        if (configFile == null || loader == null) {
            return null;
        }
        try {
            // The class's own jar first: a plugin classloader also sees its parent's
            // resources, where another plugin may declare a file of the same name.
            List<URL> own = new ArrayList<>();
            List<URL> others = new ArrayList<>();
            String location = codeSource(configClass);
            Enumeration<URL> resources = loader.getResources(SCHEMA_RESOURCE);
            while (resources.hasMoreElements()) {
                URL url = resources.nextElement();
                (location != null && url.toString().contains(location) ? own : others).add(url);
            }
            own.addAll(others);
            for (URL url : own) {
                JsonNode document;
                try (InputStream in = url.openStream()) {
                    document = JSON.readTree(in);
                }
                for (JsonNode item : document.path("files")) {
                    if (configFile.value().equals(item.path("file").asText(null))) {
                        return JSON.writeValueAsString(item);
                    }
                }
            }
        } catch (Exception ignored) {
            // An unreadable schema is no schema.
        }
        return null;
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
