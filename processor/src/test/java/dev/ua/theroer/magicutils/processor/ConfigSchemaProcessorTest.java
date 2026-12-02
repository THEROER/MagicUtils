package dev.ua.theroer.magicutils.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigSchemaProcessorTest {
    /** The annotations the processor reads; ListProcessor needs lombok and is not one of them. */
    private static final List<String> ANNOTATIONS = List.of(
            "Comment", "ConfigFile", "ConfigMessage", "ConfigReloadable", "ConfigSection", "ConfigSerializable",
            "ConfigValue", "DefaultValue", "DefaultValueProvider", "MaxValue", "MinValue",
            "NoDefaultValueProvider", "SaveTo");

    @TempDir
    Path out;

    @Test
    void writesTheCatalogShapedSchemaOfEverySampleConfig() throws Exception {
        List<Diagnostic<? extends JavaFileObject>> diagnostics = compile(sampleSources(), true);
        assertTrue(diagnostics.stream().noneMatch(d -> d.getKind() == Diagnostic.Kind.ERROR), diagnostics::toString);
        String expected = Files.readAllLines(resource("config-schema/expected.json"), StandardCharsets.UTF_8)
                .stream().collect(Collectors.joining("")) + "\n";
        assertEquals(expected, Files.readString(onlyDocument()));
        assertFalse(Files.exists(out.resolve(ConfigSchemaProcessor.LEGACY_RESOURCE)));
        assertTrue(diagnostics.stream().anyMatch(d -> d.getKind() == Diagnostic.Kind.WARNING
                && d.getMessage(Locale.ROOT).contains("@ConfigMessage on a int value")), diagnostics::toString);
    }

    @Test
    void writesNothingWithoutConfigFiles() throws Exception {
        Path src = out.resolve("src/plain/Plain.java");
        Files.createDirectories(src.getParent());
        Files.writeString(src, "package plain; public class Plain { int x = 1; }");
        compile(List.of(src.toFile()), false);
        assertFalse(Files.exists(out.resolve(ConfigSchemaProcessor.DIRECTORY)));
    }

    @Test
    void everyModuleWritesItsOwnDocument() throws Exception {
        Path a = out.resolve("src/a/A.java");
        Path b = out.resolve("src/b/B.java");
        Files.createDirectories(a.getParent());
        Files.createDirectories(b.getParent());
        Files.writeString(a, "package a;\n"
                + "import dev.ua.theroer.magicutils.config.annotations.*;\n"
                + "@ConfigFile(\"a.yml\") public class A { @ConfigValue int x = 1; }");
        Files.writeString(b, "package b;\n"
                + "import dev.ua.theroer.magicutils.config.annotations.*;\n"
                + "@ConfigFile(\"b.yml\") public class B { @ConfigValue int y = 2; }");
        // Two modules compiled into one output, as a fat jar shades them.
        compile(List.of(a.toFile()), false, "core");
        compile(List.of(b.toFile()), false, "core");
        List<String> names = documents().stream().map(p -> p.getFileName().toString()).collect(Collectors.toList());
        assertEquals(2, names.size(), names::toString);
        assertTrue(names.stream().allMatch(n -> n.matches("core-[0-9a-f]{16}\\.json")), names::toString);
        assertNotEquals(names.get(0), names.get(1));
    }

    @Test
    void theDocumentNameIsStableAndSafe() {
        assertEquals(ConfigSchemaProcessor.resource("m", Set.of("x.A", "x.B")),
                ConfigSchemaProcessor.resource("m", new java.util.TreeSet<>(List.of("x.B", "x.A"))));
        assertTrue(ConfigSchemaProcessor.resource(null, Set.of("x.A"))
                .matches("META-INF/magicutils/config-schema/[0-9a-f]{16}\\.json"));
        assertTrue(ConfigSchemaProcessor.resource("../g:p", Set.of("x.A"))
                .matches("META-INF/magicutils/config-schema/_._g_p-[0-9a-f]{16}\\.json"));
    }

    @Test
    void leavesOutAFileOutsideTheDataFolder() throws Exception {
        Path src = out.resolve("src/bad/Bad.java");
        Files.createDirectories(src.getParent());
        Files.writeString(src, "package bad;\n"
                + "import dev.ua.theroer.magicutils.config.annotations.*;\n"
                + "@ConfigFile(\"../escape.yml\") public class Bad { @ConfigValue int x = 1; }");
        List<Diagnostic<? extends JavaFileObject>> diagnostics = compile(List.of(src.toFile()), false);
        assertFalse(Files.exists(out.resolve(ConfigSchemaProcessor.DIRECTORY)));
        assertTrue(diagnostics.stream().anyMatch(d -> d.getKind() == Diagnostic.Kind.WARNING
                && d.getMessage(Locale.ROOT).contains("leaves the data folder")), diagnostics::toString);
    }

    private List<Diagnostic<? extends JavaFileObject>> compile(List<File> sources, boolean withVersion)
            throws IOException {
        return compile(sources, withVersion, null);
    }

    private List<Path> documents() throws IOException {
        try (Stream<Path> s = Files.list(out.resolve(ConfigSchemaProcessor.DIRECTORY))) {
            return s.sorted().collect(Collectors.toList());
        }
    }

    private Path onlyDocument() throws IOException {
        List<Path> all = documents();
        assertEquals(1, all.size(), all::toString);
        return all.get(0);
    }

    private List<Diagnostic<? extends JavaFileObject>> compile(List<File> sources, boolean withVersion,
            String module) throws IOException {
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        List<File> all = new ArrayList<>(sources);
        all.addAll(annotationSources());
        List<String> options = new ArrayList<>(List.of("-d", out.toString(), "-proc:only"));
        if (withVersion) {
            options.add("-A" + ConfigSchemaProcessor.OPTION_VERSION + "=1.4.2");
        }
        if (module != null) {
            options.add("-A" + ConfigSchemaProcessor.OPTION_MODULE + "=" + module);
        }
        try (StandardJavaFileManager files = javac.getStandardFileManager(diagnostics, Locale.ROOT,
                StandardCharsets.UTF_8)) {
            JavaCompiler.CompilationTask task = javac.getTask(null, files, diagnostics, options, null,
                    files.getJavaFileObjectsFromFiles(all));
            task.setProcessors(List.of(new ConfigSchemaProcessor()));
            task.call();
        }
        return diagnostics.getDiagnostics();
    }

    private static List<File> annotationSources() {
        Path dir = Paths.get(System.getProperty("magicutils.configAnnotations"));
        return ANNOTATIONS.stream().map(n -> dir.resolve(n + ".java").toFile()).collect(Collectors.toList());
    }

    private static List<File> sampleSources() throws Exception {
        try (Stream<Path> s = Files.list(resource("config-schema/sample"))) {
            return s.sorted().map(Path::toFile).collect(Collectors.toList());
        }
    }

    private static Path resource(String name) throws URISyntaxException {
        return Paths.get(ConfigSchemaProcessorTest.class.getClassLoader().getResource(name).toURI());
    }
}
