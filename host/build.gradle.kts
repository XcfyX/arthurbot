// N1 Mi9 Host remote service (t7). Pure JVM library: no Android types, no third-party
// transport dependency. The HTTP/1.1 + RFC6455 WebSocket server is implemented on java.net
// sockets so its behaviour is verifiable by offline unit tests alone.
plugins {
    kotlin("jvm")
    // Needed for `api`: Gson types appear in this module's public protocol surface
    // (`CommandOutcome.result`, `HostCommand.Function.params`, `HostJson.telemetry`), so consumers
    // must see them on their own compile classpath.
    `java-library`
    // Runs the host against a simulated robot so consoles can be developed without a Mi9.
    application
}

application {
    mainClass.set("dev.mibot.host.dev.DevHostMain")
}

// `./gradlew :host:devHost -Pport=18312` — the dev harness. Kept as a separate task name so nobody
// runs the harness by accident when they meant the tests.
//
// The port comes from a Gradle property rather than `--port`, because Gradle rejects unknown
// command-line options on a task and a documented-but-failing command is worse than none.
tasks.register<JavaExec>("devHost") {
    group = "verification"
    description = "Run the real host server against a simulated robot (no device needed). " +
        "Usage: ./gradlew :host:devHost -Pport=18312"
    mainClass.set("dev.mibot.host.dev.DevHostMain")
    classpath = sourceSets["main"].runtimeClasspath
    standardInput = System.`in`
    providers.gradleProperty("port").orNull?.let { args("--port", it) }
    providers.gradleProperty("bind").orNull?.let { args("--bind", it) }
}

// Deliberately no jvmToolchain(): the wrapper may run on a newer JDK while :core pins a 17
// toolchain. Targeting 17 bytecode from whatever JDK Gradle runs on keeps :host:test runnable
// without a second toolchain download.
kotlin { compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 } }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }

dependencies {
    // Shared credential redaction rules live in :core (pure JVM, no host dependency).
    implementation(project(":core"))
    // Same version as :core, so the artifact is already in the local Gradle cache.
    api("com.google.code.gson:gson:2.11.0")
    testImplementation(kotlin("test-junit"))
}
