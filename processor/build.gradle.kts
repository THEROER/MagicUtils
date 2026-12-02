import dev.ua.theroer.magicutils.build.target.*

plugins {
    id("java-library") // Keep direct application of java-library
    id("magicutils.repositories")
    id("magicutils.publishing")
    id("magicutils.shadow") // Shadow plugin is applied in this project to disable shadowJar
}

magicutilsPublish {
    // Build-only, never a runtime dependency: the library modules apply it as an
    // annotationProcessor (MagicUtilsAnnotationProcessingPlugin) and every
    // consumer plugin puts it on the consumer's annotation processor path
    // (addMagicUtilsConfigSchemaProcessor), where ConfigSchemaProcessor writes
    // META-INF/magicutils/config-schema/<module>-<hash>.json into the consumer's jar. Plain
    // Java 11 bytecode with no Minecraft dependency: published once.
    category = MagicUtilsPublishCategory.DEFAULT_ONLY
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(17)
    }
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 11
}

dependencies {
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
    // The tests compile sample config classes against the real annotation
    // sources (the config module itself targets a newer Java than this one).
    val annotations = rootProject.file("config/src/main/java/dev/ua/theroer/magicutils/config/annotations")
    inputs.dir(annotations)
    systemProperty("magicutils.configAnnotations", annotations.absolutePath)
}
