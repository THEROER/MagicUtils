import dev.ua.theroer.magicutils.build.target.*

plugins {
    id("magicutils.java-library")
    id("magicutils.publishing")
}

magicutilsPublish {
    category = MagicUtilsPublishCategory.COMMON_MATRIX
}

// The LeavePanel agent socket (agent-contract panel/v1/agent_socket.proto): JSONL over
// a unix socket, parsed with Gson against the proto's canonical JSON shapes. Gson and
// Brigadier are the server's (Paper, Velocity and the mod loaders ship both), so they
// stay compile-only and out of every bundle.
dependencies {
    compileOnly(libs.gson)
    compileOnly(libs.brigadier)
    compileOnly(libs.jetbrains.annotations)
    testImplementation(libs.gson)
    testImplementation(libs.brigadier)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
