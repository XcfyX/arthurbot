plugins { kotlin("jvm") }
kotlin { jvmToolchain(17) }
dependencies {
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    // The SENSORSTATUS parser lives here rather than in :app, because :app unit tests run against the
    // android.jar stub where org.json has no implementation and every call throws "not mocked". Depending
    // on the real org.json keeps the field-name contract one tested implementation instead of two.
    implementation("org.json:json:20240303")
    testImplementation(kotlin("test-junit"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}

/**
 * Software/host end-to-end rehearsal of the four P3 demos (see scripts/p3-e2e/).
 *
 * It runs the real Runtime over the simulated count-goal body and prints one verdict line per demo.
 * It opens no device: every line is SOFTWARE_SIM, and HIL/PHYSICAL are not exercised at all.
 *
 *   gradlew :core:p3E2e
 *   gradlew :core:p3E2e -Pp3only=1,3 -Pp3out=build/p3-e2e/evidence.json
 */
tasks.register<JavaExec>("p3E2e") {
    group = "verification"
    description = "Runs the four P3 demos through the Runtime on the simulated body (SOFTWARE_SIM only)."
    mainClass.set("dev.mibot.core.p3.P3RehearsalRunnerKt")
    classpath = sourceSets["test"].runtimeClasspath
    val only = providers.gradleProperty("p3only").orNull
    val out = providers.gradleProperty("p3out").orNull
    val verdicts = providers.gradleProperty("p3verdicts").orNull
    args(buildList {
        if (!only.isNullOrBlank()) addAll(listOf("--only", only))
        if (!out.isNullOrBlank()) addAll(listOf("--out", out))
        // scripts/p3-e2e/run.py passes a per-invocation path so no earlier run can be read back.
        if (!verdicts.isNullOrBlank()) addAll(listOf("--verdicts", verdicts))
    })
    // A hung demo would otherwise wait for the runner's own per-demo timeout only; keep it visible.
    systemProperty("file.encoding", "UTF-8")
    // scripts/p3-e2e/run.py starts this task through the wrapper; never up-to-date, so it re-runs.
    outputs.upToDateWhen { false }
    standardOutput = System.out
}
