package dev.ua.theroer.magicutils.processor;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.util.ElementFilter;
import javax.tools.Diagnostic;
import javax.tools.FileObject;
import javax.tools.StandardLocation;

import dev.ua.theroer.magicutils.processor.ConfigSchemaJson.Entry;
import dev.ua.theroer.magicutils.processor.ConfigSchemaJson.FileSchema;

/**
 * Writes {@code META-INF/magicutils/config-schema/<id>.json} ({@link #DIRECTORY}): the
 * config schema of every {@code @ConfigFile} class of the compilation, so a panel can
 * describe, complete and validate the plugin's config files from the jar alone, before
 * the plugin ever ran.
 *
 * <p>One document per compilation unit (module), at a path of its own: a fat jar that
 * shades several modules keeps every module's document instead of the last one
 * overwriting the others. {@code <id>} is the module name
 * ({@code -Amagicutils.configSchema.module}, reduced to {@code [A-Za-z0-9._-]}) and a
 * hash of the module's {@code @ConfigFile} class names, so two modules of the same name
 * still differ; without the option it is the hash alone. Readers read every document
 * under the directory, plus the single {@link #LEGACY_RESOURCE} that jars built before
 * carry, and merge them by file.
 *
 * <p>What it reads, exactly as {@code ConfigFieldMapper} does at runtime:
 * {@code @ConfigValue} keys (dot paths split into segments, {@code required}),
 * {@code @ConfigSection} nesting, {@code @SaveTo} (the key moves to that file under
 * its own path), {@code @Comment} (the description), {@code @MinValue}/{@code @MaxValue}
 * (constraints), enum types (allowed values, by {@code name()}), the default (the
 * field initializer when it is a constant expression, else {@code @DefaultValue}, else
 * the primitive's zero) and {@code @ConfigReloadable} ({@code apply}: {@code live} for
 * keys in a reloadable section, all keys when it names none, {@code restart} otherwise)
 * and {@code markup: minimessage} for a string marked {@code @ConfigMessage} or an
 * Adventure {@code Component} (stored as MiniMessage).
 *
 * <p>What it cannot know at compile time is left out, never guessed: a default made by
 * code (a {@code DefaultValueProvider}, a non-constant initializer), the format of an
 * {@code {ext}} path (the platform and {@code <base>.format} pick it at runtime; any
 * declared path can be switched that way, so readers match a file by its base path),
 * placeholder values ({@code {name}} stays in {@code file} as written), the type of a
 * field serialized by a custom adapter ({@code unknown}).
 *
 * <p>Options: {@code -Amagicutils.configSchema.locale=<locale>} (the language of the
 * comments, default {@code en}), {@code -Amagicutils.configSchema.version=<version>}
 * (the plugin version recorded as the descriptions' {@code upstream_version}),
 * {@code -Amagicutils.configSchema.module=<name>} (the readable part of the document's
 * name).
 */
public class ConfigSchemaProcessor extends AbstractProcessor {
    /** The directory holding one document per module of the jar. */
    public static final String DIRECTORY = "META-INF/magicutils/config-schema/";
    /** The single document jars built before {@link #DIRECTORY} carry; read, no longer written. */
    public static final String LEGACY_RESOURCE = "META-INF/magicutils/config-schema.json";
    static final String OPTION_LOCALE = "magicutils.configSchema.locale";
    static final String OPTION_VERSION = "magicutils.configSchema.version";
    static final String OPTION_MODULE = "magicutils.configSchema.module";

    private static final String ANNOTATIONS = "dev.ua.theroer.magicutils.config.annotations.";
    private static final String CONFIG_FILE = ANNOTATIONS + "ConfigFile";
    private static final int MAX_SECTION_DEPTH = 32;

    private final Map<String, FileSchema> files = new TreeMap<>();
    private final Set<String> classes = new TreeSet<>();
    private ConfigSchemaTypes types;
    private boolean written;

    /** Default constructor for service loader. */
    public ConfigSchemaProcessor() {
    }

    @Override
    public synchronized void init(ProcessingEnvironment env) {
        super.init(env);
        this.types = new ConfigSchemaTypes(env);
    }

    @Override
    public Set<String> getSupportedAnnotationTypes() {
        return Set.of(CONFIG_FILE);
    }

    @Override
    public Set<String> getSupportedOptions() {
        return Set.of(OPTION_LOCALE, OPTION_VERSION, OPTION_MODULE);
    }

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latestSupported();
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
        TypeElement configFile = processingEnv.getElementUtils().getTypeElement(CONFIG_FILE);
        if (configFile != null) {
            for (Element e : round.getElementsAnnotatedWith(configFile)) {
                if (e instanceof TypeElement) {
                    collect((TypeElement) e);
                }
            }
        }
        if (round.processingOver() && !written && !files.isEmpty()) {
            written = true;
            write();
        }
        // Never claims: NoOpProcessor and others still see the annotation.
        return false;
    }

    private void collect(TypeElement type) {
        AnnotationMirror cf = mirror(type, "ConfigFile");
        String file = normalizeFile(type, string(cf, "value"));
        if (file == null) {
            return;
        }
        classes.add(type.getQualifiedName().toString());
        AnnotationMirror reloadable = mirror(type, "ConfigReloadable");
        List<String> live = reloadable == null ? null : strings(reloadable, "sections");
        walk(type, file, Collections.emptyList(), live, 0);
    }

    /** {@code live}: null = nothing reloads, empty = everything does, else these sections. */
    private void walk(TypeElement cls, String file, List<String> prefix, List<String> live, int depth) {
        if (depth > MAX_SECTION_DEPTH) {
            warn(cls, "config sections nest deeper than " + MAX_SECTION_DEPTH + "; the rest is left out");
            return;
        }
        for (VariableElement field : fields(cls)) {
            AnnotationMirror value = mirror(field, "ConfigValue");
            AnnotationMirror section = mirror(field, "ConfigSection");
            if (value == null && section == null) {
                continue;
            }
            List<String> own = segments(ownPath(field, value, section));
            List<String> path = new ArrayList<>(prefix);
            path.addAll(own);
            if (section != null) {
                TypeElement sectionType = types.typeElement(field.asType());
                if (sectionType != null) {
                    walk(sectionType, file, path, live, depth + 1);
                }
                continue;
            }
            String target = file;
            List<String> key = path;
            AnnotationMirror saveTo = mirror(field, "SaveTo");
            if (saveTo != null) {
                target = normalizeFile(field, string(saveTo, "value"));
                key = own;
                if (target == null) {
                    continue;
                }
            }
            Entry entry = types.entry(field, key);
            entry.required = Boolean.TRUE.equals(raw(value, "required"));
            entry.apply = isLive(path, live) ? "live" : "restart";
            AnnotationMirror comment = mirror(field, "Comment");
            String text = comment == null ? null : string(comment, "value");
            entry.description = text == null || text.isBlank() ? null : text.strip();
            Object min = raw(mirror(field, "MinValue"), "value");
            Object max = raw(mirror(field, "MaxValue"), "value");
            entry.min = min instanceof Number ? ((Number) min).doubleValue() : null;
            entry.max = max instanceof Number ? ((Number) max).doubleValue() : null;
            if (mirror(field, "ConfigMessage") != null) {
                if (entry.type.equals("string") || entry.type.equals("list<string>")) {
                    entry.markup = "minimessage";
                } else {
                    warn(field, "@ConfigMessage on a " + entry.type + " value; only a string or a"
                            + " list of strings is a message, so it is not marked");
                }
            }
            FileSchema schema = files.computeIfAbsent(target, f -> new FileSchema(f, format(f)));
            if (schema.entries.putIfAbsent(key, entry) != null) {
                warn(field, "config key " + String.join(".", key) + " of " + target
                        + " is declared twice; the schema keeps the first");
            }
        }
    }

    private static boolean isLive(List<String> path, List<String> live) {
        if (live == null) {
            return false;
        }
        if (live.isEmpty()) {
            return true;
        }
        String dotted = String.join(".", path);
        for (String section : live) {
            String s = section.trim();
            if (dotted.equals(s) || dotted.startsWith(s + ".")) {
                return true;
            }
        }
        return false;
    }

    private static String ownPath(VariableElement field, AnnotationMirror value, AnnotationMirror section) {
        String path = value != null ? string(value, "value") : null;
        if ((path == null || path.isEmpty()) && section != null) {
            path = string(section, "value");
        }
        return path == null || path.isEmpty() ? field.getSimpleName().toString() : path;
    }

    private static List<String> segments(String dotted) {
        return Arrays.asList(dotted.split("\\."));
    }

    /** Root-first, like {@code ConfigFieldMapper#getConfigFields}. */
    private List<VariableElement> fields(TypeElement cls) {
        List<TypeElement> chain = new ArrayList<>();
        for (TypeElement c = cls; c != null && !c.getQualifiedName().contentEquals("java.lang.Object");
                c = types.typeElement(c.getSuperclass())) {
            chain.add(0, c);
        }
        List<VariableElement> out = new ArrayList<>();
        for (TypeElement c : chain) {
            out.addAll(ElementFilter.fieldsIn(c.getEnclosedElements()));
        }
        return out;
    }

    /** As {@code ConfigMetadata} resolves it: normalized, inside the data folder. */
    private String normalizeFile(Element where, String path) {
        if (path == null || path.isEmpty()) {
            warn(where, "empty config file path; left out of the schema");
            return null;
        }
        Path normalized = Paths.get(path).normalize();
        String s = normalized.toString().replace('\\', '/');
        if (normalized.isAbsolute() || s.equals("..") || s.startsWith("../") || s.isEmpty()) {
            warn(where, "config file path " + path + " leaves the data folder; left out of the schema");
            return null;
        }
        return s;
    }

    /** The format the declared path names; none for {ext} or an extension the panel cannot parse. */
    private static String format(String file) {
        String lower = file.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith(".yml") || lower.endsWith(".yaml")) {
            return "yaml";
        }
        if (lower.endsWith(".toml")) {
            return "toml";
        }
        if (lower.endsWith(".json")) {
            return "json";
        }
        return null;
    }

    private void write() {
        String locale = processingEnv.getOptions().getOrDefault(OPTION_LOCALE, "en");
        String version = processingEnv.getOptions().getOrDefault(OPTION_VERSION, "");
        String text = ConfigSchemaJson.document(files.values(), locale, version);
        String resource = resource(processingEnv.getOptions().get(OPTION_MODULE), classes);
        try {
            FileObject out = processingEnv.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "", resource);
            try (Writer w = out.openWriter()) {
                w.write(text);
            }
        } catch (IOException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                    "cannot write " + resource + ": " + e.getMessage());
        }
    }

    /** {@code <DIRECTORY><module>-<hash>.json}, or {@code <DIRECTORY><hash>.json} without a module. */
    static String resource(String module, Set<String> classes) {
        Set<String> sorted = new TreeSet<>(classes);
        String name = module == null ? "" : module.replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.startsWith(".")) {
            name = "_" + name.substring(1);
        }
        String hash;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(String.join("\n", sorted).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            hash = hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is a required JDK algorithm", e);
        }
        return DIRECTORY + (name.isEmpty() ? hash : name + "-" + hash) + ".json";
    }

    private void warn(Element where, String message) {
        processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING, message, where);
    }

    static AnnotationMirror mirror(Element element, String simpleName) {
        for (AnnotationMirror m : element.getAnnotationMirrors()) {
            TypeElement t = (TypeElement) m.getAnnotationType().asElement();
            if (t.getQualifiedName().contentEquals(ANNOTATIONS + simpleName)) {
                return m;
            }
        }
        return null;
    }

    /** The annotation's explicit value of {@code name}; null when absent (the default). */
    static Object raw(AnnotationMirror m, String name) {
        if (m == null) {
            return null;
        }
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> e : m.getElementValues().entrySet()) {
            if (e.getKey().getSimpleName().contentEquals(name)) {
                return e.getValue().getValue();
            }
        }
        return null;
    }

    static String string(AnnotationMirror m, String name) {
        Object v = raw(m, name);
        return v instanceof String ? (String) v : null;
    }

    private static List<String> strings(AnnotationMirror m, String name) {
        List<String> out = new ArrayList<>();
        Object v = raw(m, name);
        if (v instanceof List) {
            for (Object item : (List<?>) v) {
                Object s = item instanceof AnnotationValue ? ((AnnotationValue) item).getValue() : item;
                if (s instanceof String && !((String) s).isBlank()) {
                    out.add((String) s);
                }
            }
        }
        return out;
    }
}
