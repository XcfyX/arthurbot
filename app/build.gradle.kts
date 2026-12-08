import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties

plugins {
    id("com.android.application")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "dev.mibot.runtime"
    compileSdk = 36
    defaultConfig {
        applicationId = providers.gradleProperty("mibotApplicationId").orElse("dev.mibot.runtime").get().also {
            require(it in setOf("dev.mibot.runtime", "dev.mibot.runtime.dlink", "dev.mibot.console.remote"))
        }
        manifestPlaceholders["mibotAppLabel"] = when (applicationId) { "dev.mibot.runtime.dlink" -> "MiBot 9 双链路测试"; "dev.mibot.console.remote" -> "MiBot 遥控"; else -> "MiBot 9" }
        buildConfigField("boolean", "CONSOLE_ONLY", (applicationId == "dev.mibot.console.remote").toString())
        minSdk = 28
        targetSdk = 36
        ndk {
            // 小米 9 (骁龙 855) 仅需 arm64-v8a，剔除其余架构使 APK 体积从 207MB 缩减至 ~70MB，无线 OTA 提速 3 倍。
            abiFilters += listOf("arm64-v8a")
        }
        versionCode = providers.gradleProperty("mibotVersionCode").orElse("4").get().toInt().also { require(it >= 4) }
        versionName = providers.gradleProperty("mibotVersionName").orElse("0.2.2-cloud-rc1").get()
        val sourceCommit = providers.gradleProperty("mibotSourceCommit").orElse("UNKNOWN").get()
        require(sourceCommit == "UNKNOWN" || sourceCommit.matches(Regex("[0-9a-f]{40}"))) { "mibotSourceCommit must be a full Git SHA" }
        buildConfigField("String", "BUILD_SOURCE_SHA", "\"$sourceCommit\"")
        // Enable only after an external Auditor decision is recorded for this candidate.
        val auditRef = providers.gradleProperty("mibotMotorAuditRef").orElse("").get()
        val approved = providers.gradleProperty("mibotMotorBenchApproved").orElse("false").get() == "true" && auditRef.isNotBlank()
        buildConfigField("boolean", "MOTOR_BENCH_APPROVED", approved.toString())
        buildConfigField("String", "MOTOR_AUDIT_REF", "\"" + auditRef.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
        // 体脂秤记录仓库：凭据只在本机注入（-P / 环境变量 / 未跟踪的 afu-scale.local.properties），
        // 不进版本库，也没有内置默认值；缺失时对应功能报“未配置”，构建仍成功。
        val afuScaleProps = Properties().also { props ->
            val file = rootProject.file("afu-scale.local.properties")
            if (file.exists()) file.inputStream().use { props.load(it) }
        }
        fun injectedValue(key: String, fallback: String): String =
            (providers.gradleProperty(key).orNull ?: System.getenv(key) ?: afuScaleProps.getProperty(key) ?: fallback)
                .replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "AFU_GITHUB_REPO",
            "\"" + injectedValue("AFU_GITHUB_REPO", "XcfyX/afu-scale-records") + "\"")
        buildConfigField("String", "AFU_GITHUB_BRANCH",
            "\"" + injectedValue("AFU_GITHUB_BRANCH", "main") + "\"")
        buildConfigField("String", "AFU_GITHUB_TOKEN", "\"" + injectedValue("AFU_GITHUB_TOKEN", "") + "\"")
        // 只读局域网接口（体脂秤 App 读数据用）。口令必须由本机注入；缺失时主 App 关闭该接口。
        buildConfigField("int", "AFU_SCALE_LAN_PORT",
            injectedValue("AFU_SCALE_LAN_PORT", "18312").toInt().toString())
        buildConfigField("int", "AFU_SCALE_DISCOVERY_PORT",
            injectedValue("AFU_SCALE_DISCOVERY_PORT", "18313").toInt().toString())
        buildConfigField("String", "AFU_SCALE_LAN_TOKEN",
            "\"" + injectedValue("AFU_SCALE_LAN_TOKEN", "") + "\"")
        buildConfigField("String", "AFU_SCALE_LAN_NAME", "\"" + injectedValue("AFU_SCALE_LAN_NAME", "MiBot9") + "\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildFeatures { compose = true; buildConfig = true }
    androidResources { noCompress += listOf("tflite", "onnx", "txt") }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    testOptions { animationsDisabled = true }
}
dependencies {
    implementation(project(":core"))
    // N1 remote host service: the protocol and both servers live in a pure-JVM module, so they can be
    // tested without a device. One-way dependency — the app knows about :host, never the reverse.
    implementation(project(":host"))
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // 全本地端侧语音引擎（Silero VAD + Paraformer 中文离线 ASR，支持「阿瑟」唤醒、连续对话与自然插话打断）
    implementation(files("libs/sherpa-onnx-2.0.3.aar"))
    implementation("io.github.webrtc-sdk:android:150.7871.04")
    implementation("com.github.mik3y:usb-serial-for-android:3.10.0")
    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    // ActivityResult APIs need Fragment >= 1.3; pin a compatible version for Android lint.
    implementation("androidx.fragment:fragment:1.8.9")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")
    implementation("com.google.mediapipe:tasks-vision:1.0.0")
    // 2.3.x requires Kotlin 2.4 metadata; keep the app's Kotlin 2.1 toolchain.
    implementation("com.google.ai.edge.litert:litert:2.0.3")
    // 本地生成二维码：只需要 core（纯 JVM 编码），不带带相机器件的 android artifact。
    implementation("com.google.zxing:core:3.5.2")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    // Android 16: older Espresso reflectively calls removed InputManager.getInstance().
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.05.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

// The ~33 MB MiDaS model is downloaded once into a verified Gradle cache, not committed to Git.
// A preseeded app/src/main/assets/depth/midas_small_256_fp16.tflite is also accepted.
// Skip only for unrelated/offline builds: -PmibotSkipDepthModel=true (depth reports UNAVAILABLE).
val midasFileName = "midas_small_256_fp16.tflite"
val midasSha256 = "bec9bce704789e504ec306196fcb0aabe90fd25c2b9d7db382339741950890ca"
val generatedVisionAssets = layout.buildDirectory.dir("generated/mibot-vision-assets")
android.sourceSets.getByName("main").assets.srcDir(generatedVisionAssets)
val bundleMidasModel = tasks.register("bundleMidasModel") {
    val output = generatedVisionAssets.map { it.file("depth/" + midasFileName).asFile }
    outputs.file(output)
    inputs.property("mibotSkipDepthModel", providers.gradleProperty("mibotSkipDepthModel").orElse("false"))
    inputs.property("mibotApplicationId", providers.gradleProperty("mibotApplicationId").orElse("dev.mibot.runtime"))
    doLast {
        val dst = output.get()
        dst.parentFile.mkdirs()
        if (providers.gradleProperty("mibotSkipDepthModel").orElse("false").get() == "true" ||
            providers.gradleProperty("mibotApplicationId").orElse("dev.mibot.runtime").get() == "dev.mibot.console.remote") {
            dst.delete()
            logger.lifecycle("MiBot depth asset skipped: inference will be UNAVAILABLE")
            return@doLast
        }
        fun valid(file: File): Boolean {
            if (!file.isFile) return false
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { stream ->
                val block = ByteArray(65536)
                while (true) {
                    val n = stream.read(block)
                    if (n < 0) break
                    digest.update(block, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) } == midasSha256
        }
        if (valid(dst)) return@doLast
        val local = file("src/main/assets/depth/" + midasFileName)
        if (valid(local)) {
            dst.delete()
            logger.lifecycle("Using preseeded verified MiDaS model")
            return@doLast
        }
        val cache = File(gradle.gradleUserHomeDir, "caches/mibot-vision/" + midasSha256 + ".tflite")
        if (!valid(local) && !valid(cache)) {
            cache.parentFile.mkdirs()
            val part = File(cache.parentFile, cache.name + ".part")
            part.delete()
            try {
                val url = URL("https://huggingface.co/litert-community/MiDaS-small/resolve/60029dd423757afaed8f7a38fb4042b105ca1f6e/midas_small_256_fp16.tflite")
                val connection = url.openConnection()
                connection.connectTimeout = 20000
                connection.readTimeout = 120000
                connection.getInputStream().use { source ->
                    part.outputStream().buffered().use { sink -> source.copyTo(sink) }
                }
                check(valid(part)) { "MiDaS asset SHA-256 mismatch: refuse to bundle" }
                Files.move(part.toPath(), cache.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } finally {
                part.delete()
            }
        }
        val source = if (valid(local)) local else cache
        check(valid(source)) { "MiDaS asset unavailable or checksum mismatch" }
        Files.copy(source.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        logger.lifecycle("Bundled verified MiDaS Small model")
    }
}
tasks.matching {
    it.name == "preBuild" || (it.name.startsWith("merge") && it.name.endsWith("Assets"))
}.configureEach { dependsOn(bundleMidasModel) }
