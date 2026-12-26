import org.gradle.api.tasks.PathSensitivity

plugins { id("com.android.application") }

kotlin {
    compilerOptions {
        // AGP 9 内置 Kotlin 用 compilerOptions 取代 android.kotlinOptions。
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21
    }
}

val forkRelease = providers.gradleProperty("ledgerFork").orNull == "true"
val deviceSandbox = providers.gradleProperty("ledgerDeviceSandbox").orNull == "true"
val migrationWritesRequested = providers.gradleProperty("ledgerMigrationWrites").orNull == "true"

// 拾账采用 4 段版本号 x.y.z.q（兼容 3 段历史版本；tag 统一为 vx.y.z.q）：
// x = 架构/大改版，y = 重大功能，z = 常规功能/体验优化，q = 补丁/Bug修复。
// versionCode 自动按 x*10_000_000 + y*100_000 + z*1_000 + q 计算，保持与历史 20_405_000 单调递增兼容。
fun computeVersionCode(version: String): Int {
    val parts = version.substringBefore('-').split('.').map { it.toInt() }
    require(parts.size in 3..4) { "versionName 必须为 x.y.z 或 x.y.z.q：$version" }
    val (x, y, z) = parts
    val q = parts.getOrElse(3) { 0 }
    require(y in 0..99 && z in 0..99 && q in 0..999) { "版本号段越界：$version" }
    return x * 10_000_000 + y * 100_000 + z * 1_000 + q
}

val appVersion = "2.5.0.5-preview.1"
val versionCodeValue = computeVersionCode(appVersion)
val signedUpdateChannel = forkRelease && !deviceSandbox

val ledgerAbi = providers.gradleProperty("ledgerAbi").getOrElse("arm64-v8a")
require(ledgerAbi in listOf("arm64-v8a", "x86_64")) { "Unsupported ledger ABI" }

// 关于页的更新日志与发布脚本共用 .github/FORK_RELEASE_NOTES.md，只取当前版本小节。
// 用 fileContents 声明文件输入，配置缓存能正确跟踪发行说明的变化。
val releaseNotesText = providers.fileContents(
    rootProject.layout.projectDirectory.file(".github/FORK_RELEASE_NOTES.md")
).asText

fun releaseNotesLiteral(version: String): String {
    val lines = releaseNotesText.orNull?.lines() ?: return "\"\""
    val start = lines.indexOfFirst { it.trim() == "## 拾账 $version" }
    if (start < 0) return "\"\""
    // 标题和条目之间通常空一行，从第一条列表项开始，遇到空行结束。
    val section = lines.drop(start + 1)
    val first = section.indexOfFirst { it.startsWith("- ") }
    if (first < 0) return "\"\""
    val notes = section.drop(first).takeWhile { it.startsWith("- ") }
        .map { it.removePrefix("- ").replace("**", "").replace(Regex("\\s+"), " ").trim() }
        .filter { it.isNotEmpty() }
        .take(6)
        .map { it.take(120) }
    // 条目用 Java 的 \u001F 转义连接，运行时再切开；引号和反斜杠需转义才能成为合法字面量。
    val body = notes.joinToString("\\u001F") { it.replace("\\", "\\\\").replace("\"", "\\\"") }
    return "\"$body\""
}

val webProtectionDirectory = rootProject.layout.projectDirectory.dir("tools/web-protection")
val installReleaseWebTools = tasks.register<Exec>("installReleaseWebTools") {
    description = "Installs the locked, build-time-only JavaScript protection tool."
    inputs.files(webProtectionDirectory.file("package.json"), webProtectionDirectory.file("package-lock.json"))
    outputs.dir(webProtectionDirectory.dir("node_modules"))
    workingDir(webProtectionDirectory)
    if (System.getProperty("os.name").startsWith("Windows")) {
        commandLine("cmd", "/c", "npm.cmd", "ci", "--ignore-scripts", "--no-audit", "--no-fund")
    } else {
        commandLine("npm", "ci", "--ignore-scripts", "--no-audit", "--no-fund")
    }
}

// PrepareLedgerAssets 已迁到 buildSrc：Gradle 9 不允许实例化脚本内定义的任务类。
android {
    namespace = "net.ankio.ledger"
    compileSdk = 37
    // Keep the fixed Chinese interface available even when installed on an English device.
    bundle { language { enableSplit = false } }
    defaultConfig {
        applicationId = "asia.xeu.shizhang"
        minSdk = 30
        targetSdk = 36
        // 各构建变体统一使用拾账版本号，发行标签应与 versionName 对应。
        val versionNameValue = appVersion
        versionCode = versionCodeValue
        versionName = versionNameValue
        // 只有正式发行变体接入独立的签名清单，调试包和设备沙盒保持离线自检。
        buildConfigField("boolean", "ONLINE_UPDATE", "false")
        buildConfigField("String", "UPDATE_REPOSITORY", "\"\"")
        buildConfigField("String", "UPDATE_FEED", "\"\"")
        buildConfigField("String", "UPDATE_MIRRORS", "\"\"")
        buildConfigField("String", "UPDATE_PAGE", "\"\"")
        // 正式包（asia.xeu.shizhang 的 debug 与 release）开启迁移写入：用户已取消 R11 演练，
        // 改以真实旧版 ZIP 导入作为验收。隔离 QA 沙盒仍在 debug 变体里按 ledgerMigrationWrites 覆盖。
        buildConfigField("boolean", "LEDGER_MIGRATION_WRITES", "true")
        // 关于页展示当前版本更新日志；与发布脚本读同一份发行说明，缺失时留空即可。
        buildConfigField("String", "RELEASE_NOTES", releaseNotesLiteral(versionNameValue))
        buildConfigField("String", "LOCAL_OCR_ENGINE", "\"paddle-v6-tiny\"")
        buildConfigField("String", "LOCAL_OCR_LABEL", "\"PaddleOCR V6 Tiny\"")
        testInstrumentationRunner = providers.gradleProperty("ledgerTestRunner").getOrElse("androidx.test.runner.AndroidJUnitRunner")
        ndk { abiFilters += ledgerAbi }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    // jvmTarget 已在顶部 kotlin.compilerOptions 设置，默认跟随 targetCompatibility。
    buildFeatures { buildConfig = true }
    // ADK 经 google-auth-library 带入多个 jar，各自带 META-INF/INDEX.LIST 等非运行时元数据，
    // 打包时会因路径重复而失败；这些文件对 APK 运行无意义，统一排除。
    packaging {
        resources {
            excludes += setOf("META-INF/INDEX.LIST", "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/*.kotlin_module")
        }
    }
    // Every variant consumes one generated copy: no duplicate asset overlays and no source rewriting.
    sourceSets.getByName("main").assets.directories.clear()
    if (signedUpdateChannel) {
        sourceSets.getByName("release").manifest.srcFile("src/fork/AndroidManifest.xml")
    }
    if (deviceSandbox) {
        sourceSets.getByName("debug").manifest.srcFile("src/deviceSandbox/AndroidManifest.xml")
    }
    buildTypes {
        debug {
            if (deviceSandbox) {
                // AGP 按最终 applicationId 生成对应的 .test 包和 instrumentation 目标。
                applicationIdSuffix = ".deviceqa"
                buildConfigField("boolean", "LEDGER_MIGRATION_WRITES", migrationWritesRequested.toString())
            }
            // 调试包允许明文 HTTP，便于连接本机或局域网服务；发布包保持系统默认禁止。
            manifestPlaceholders["cleartextTraffic"] = "true"
        }
        release {
            if (signedUpdateChannel) {
                buildConfigField("boolean", "ONLINE_UPDATE", "true")
                buildConfigField("String", "UPDATE_REPOSITORY", "\"Xeubad/shizhang\"")
            }
            isDebuggable = false
            isJniDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            manifestPlaceholders["cleartextTraffic"] = "false"
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
}

androidComponents {
    onVariants { variant ->
        val protected = variant.buildType == "release"
        val assetsTask = tasks.register<PrepareLedgerAssets>("prepare${variant.name.replaceFirstChar { it.uppercase() }}LedgerAssets") {
            sourceAssets.set(layout.projectDirectory.dir("src/main/assets"))
            protectionTools.set(webProtectionDirectory)
            protectionSources.from(webProtectionDirectory.file("prepare-assets.cjs"),
                rootProject.file("LICENSE"),
                webProtectionDirectory.file("package.json"), webProtectionDirectory.file("package-lock.json"),
                webProtectionDirectory.file("LICENSE.javascript-obfuscator.BSD"))
            protectJavaScript.set(protected)
            targetAbi.set(ledgerAbi)
            runtimeCoordinates.set(providers.provider {
                configurations.getByName("${variant.name}RuntimeClasspath").incoming.resolutionResult.allComponents
                    .mapNotNull { it.moduleVersion?.let { id -> "${id.group}:${id.name}:${id.version}" } }.distinct()
            })
            v6Inputs.from(rootProject.file("scripts/prepare-ledger-v6-assets.py"),
                rootProject.file("third_party/ocr-runtime/config/upstream-lock.json"), rootProject.file("third_party/ocr-runtime/config/ledger-v6-runtime-lock.json"),
                rootProject.fileTree("third_party/ocr-runtime/licenses"),
                rootProject.fileTree(".tools/ocr-ab/sdk/src/main"), rootProject.file(".tools/ocr-ab/sdk/LICENSE"),
                rootProject.file(".tools/ocr-ab/sdk/proguard-rules.pro"),
                rootProject.fileTree(".tools/ocr-ab/v6-assets"), rootProject.fileTree(".tools/ocr-native") { include("*-$ledgerAbi.aar") })
            outputDirectory.set(layout.buildDirectory.dir("generated/ledgerAssets/${variant.name}"))
            if (protected) dependsOn(installReleaseWebTools)
        }
        variant.sources.assets?.addGeneratedSourceDirectory(assetsTask, PrepareLedgerAssets::outputDirectory)
    }
}
dependencies {
    implementation(project(":core"))
    implementation(project(":paddle-ocr-sdk"))
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // WebDAV 需要 PROPFIND 等 HttpURLConnection 不支持的请求方法；版本与 ADK 传递依赖保持一致。
    implementation("com.squareup.okhttp3:okhttp:5.3.2")
    implementation("com.google.code.gson:gson:2.13.2")
    // 评估用：ADK Kotlin Android 核心与 OpenAI 兼容接入，验证依赖树能否在 AGP 9 下解析。
    implementation("com.google.adk:google-adk-kotlin-core-android:1.7.0") {
        // kxml2 与 Android 平台内置的 org.xmlpull.v1 / KXmlParser 重复，R8 会报 library/program class 冲突。
        exclude(group = "net.sf.kxml", module = "kxml2")
    }
    implementation("com.google.adk:google-adk-kotlin-integrations-openai-android:1.7.0") {
        exclude(group = "net.sf.kxml", module = "kxml2")
    }
    testImplementation("junit:junit:4.13.2")
    // Android 单元测试里的 org.json 是桩实现，视觉 AI 解析测试需要真实 JSON。
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
