import com.android.build.api.variant.BuildConfigField
import com.android.build.api.variant.TestComponent
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// 网络（tailnet / 代理 / mosh 中继）的 Go 部分：scripts/build-netbridge.sh 生成，不入库。
val netbridgeAar = file("libs/netbridge.aar")
// 通用核心引擎（Rust + UniFFI）：scripts/build-rust-core.sh 生成，不入库。
val rustCoreDir = file("libs/rust-core")

// Opt-in profiling builds always use the local debug signature.
val validation = providers.gradleProperty("moke.validation").orNull.toBoolean()
val currentApplicationId = "com.mokelabs.terminal"
val legacyApplicationId = "com.briqt.moke"
// Which of the two package names to build. Both builds can pass data to each other.
val legacy = when (val edition = providers.gradleProperty("moke.edition").orNull ?: "legacy") {
    "legacy" -> true
    "new" -> false
    else -> throw GradleException("Unknown moke.edition '$edition' (pass 'legacy' or 'new')")
}
// The version that is offered under the new package name when the installed app is too old to pass its data on.
val lastLegacyVersion = providers.gradleProperty("moke.lastLegacyVersion").orNull ?: "0.3.0"
val releaseKeyPath = if (validation) null else System.getenv("MOKE_KEYSTORE")

fun otherPackageFor(appId: String, legacy: Boolean): String {
    val selfBase = if (legacy) legacyApplicationId else currentApplicationId
    val otherBase = if (legacy) currentApplicationId else legacyApplicationId
    return if (appId == selfBase || appId.startsWith("$selfBase.")) {
        otherBase + appId.removePrefix(selfBase)
    } else {
        "$appId.none"
    }
}

android {
    namespace = "com.briqt.moke"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = if (legacy) legacyApplicationId else currentApplicationId
        minSdk = 30
        targetSdk = 36
        versionCode = 92
        versionName = "0.3.0-rc.3"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables { useSupportLibrary = true }
        // 原生库只提供 arm64-v8a。
        ndk { abiFilters += "arm64-v8a" }

        // 可选崩溃上报端点：默认留空（源码自编译零外联），仅由官方构建期环境变量注入。
        fun escapedBuildConfig(name: String): String =
            (System.getenv(name) ?: "")
                .replace("\r", "")
                .replace("\n", "")
                .trim()
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
        buildConfigField("String", "LAST_LEGACY_VERSION", "\"$lastLegacyVersion\"")
        buildConfigField("String", "CRASH_REPORT_URL", "\"${escapedBuildConfig("MOKE_CRASH_REPORT_URL")}\"")
        buildConfigField("String", "CRASH_REPORT_TOKEN", "\"${escapedBuildConfig("MOKE_CRASH_REPORT_TOKEN")}\"")
    }

    signingConfigs {
        // 稳定发布签名：CI 通过 MOKE_* 环境变量（来自 GitHub secrets）注入 keystore。
        // 本地无环境变量时不配置，release 构建回退到 debug 签名，方便本地出包。
        create("release") {
            if (!releaseKeyPath.isNullOrBlank() && file(releaseKeyPath).exists()) {
                storeFile = file(releaseKeyPath)
                storePassword = System.getenv("MOKE_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("MOKE_KEY_ALIAS")
                keyPassword = System.getenv("MOKE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            isDebuggable = true
        }
        release {
            if (validation) {
                applicationIdSuffix = ".review"
                versionNameSuffix = "-review"
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 有稳定 keystore 用它（各版本签名一致，可升级安装）；否则回退 debug（本地）。
            signingConfig = if (!releaseKeyPath.isNullOrBlank())
                signingConfigs.getByName("release")
            else
                signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    sourceSets {
        val profilingManifest = "src/validation/AndroidManifest.xml"
        getByName("debug").manifest.srcFile(profilingManifest)
        if (validation) getByName("release").manifest.srcFile(profilingManifest)
        // Fixtures both the host tests and the device tests use.
        getByName("test").kotlin.directories.add("src/sharedTest/java")
        getByName("androidTest").kotlin.directories.add("src/sharedTest/java")
        getByName("test").resources.directories.add("../core/crates/moke-domain/tests/fixtures")
        getByName("test").resources.directories.add("../core/crates/moke-domain/src/tmux_plan/scripts")
        getByName("test").resources.directories.add("../core/crates/moke-text/tests/fixtures")
        getByName("test").resources.directories.add("../core/crates/moke-ssh/tests/fixtures")
        getByName("main") {
            jniLibs.directories.add("libs/rust-core/jniLibs")
            kotlin.directories.add("libs/rust-core/kotlin")
            assets.directories.add("libs/rust-core/assets")
        }
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            val hostLibDir = rustCoreDir.resolve("host")
            it.inputs.dir(hostLibDir)
                .withPropertyName("rustCoreHostLibs")
                .withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
            it.jvmArgs(
                "--enable-native-access=ALL-UNNAMED",
                "--add-opens=java.base/java.lang=ALL-UNNAMED",
                "--add-opens=java.base/java.util=ALL-UNNAMED",
                "--add-opens=java.base/java.io=ALL-UNNAMED",
                "--add-opens=java.base/java.net=ALL-UNNAMED",
                "--add-opens=java.base/java.security=ALL-UNNAMED",
                "--add-opens=java.base/java.text=ALL-UNNAMED",
                "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED",
                // Android SystemCleaner delegates to CleanerFactory on the host JVM.
                "--add-exports=java.base/jdk.internal.ref=ALL-UNNAMED",
                "--add-opens=java.desktop/java.awt.font=ALL-UNNAMED",
            )
            it.systemProperty("jna.library.path", hostLibDir.absolutePath)
            // The short form leaves out the message, and a build server keeps nothing but this log.
            it.testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            for (prop in listOf("http.proxyHost", "http.proxyPort", "https.proxyHost", "https.proxyPort", "http.nonProxyHosts", "https.nonProxyHosts")) {
                System.getProperty(prop)?.takeIf { v -> v.isNotBlank() }?.let { v -> it.systemProperty(prop, v) }
            }
        }
    }

    packaging {
        dex {
            // minSdk ≥ 28 时 AGP 默认不压缩 dex（面向应用商店按需压缩下载）；moke 直接分发 APK，
            // 不压缩会让下载体积翻倍以上，故保持压缩。
            useLegacyPackaging = true
        }
        jniLibs {
            // 与 dex 同理：直接分发 APK，压缩原生库以减小下载体积，安装时再解压。
            useLegacyPackaging = true
            // 旧构建在工作区留下的客户端程序：不再使用，也不打包。
            excludes += "**/libmosh-client.so"
        }
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/LICENSE.md",
                "META-INF/LICENSE-notice.md",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/NOTICE.md",
                "META-INF/INDEX.LIST",
                "META-INF/*.kotlin_module"
            )
        }
    }
}

androidComponents {
    onVariants { variant ->
        val otherPackage = variant.applicationId.map { otherPackageFor(it, legacy) }
        variant.manifestPlaceholders.put("otherPackage", otherPackage)
        for (test in variant.nestedComponents.filterIsInstance<TestComponent>()) {
            test.manifestPlaceholders.put("otherPackage", otherPackage)
        }
        variant.buildConfigFields?.put("LEGACY", BuildConfigField("boolean", legacy, null))
        variant.buildConfigFields?.put("OTHER_PACKAGE", otherPackage.map { BuildConfigField("String", "\"$it\"", null) })
        variant.sources.manifests.addStaticManifestFile("src/${if (legacy) "legacy" else "new"}/AndroidManifest.xml")
    }
}

dependencies {
    implementation(project(":terminal-view"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.browser)

    implementation(files(netbridgeAar))
    implementation(variantOf(libs.jna) { artifactType("aar") })
    implementation(libs.okhttp)

    debugImplementation(libs.androidx.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    testImplementation(libs.jna)
    testImplementation(libs.robolectric)
    constraints {
        // Keep the test runner's transitive provider on the verified version.
        testImplementation("org.bouncycastle:bcprov-jdk18on:1.87")
    }
    testImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
}

tasks.matching { it.name == "preBuild" }.configureEach {
    doFirst {
        // Verification only: never download fonts/tools or rebuild the Go/webviewer artifacts here.
        for (script in listOf(
            "scripts/verify-netbridge.sh",
            "scripts/verify-rust-core.sh",
            "scripts/verify-elf-alignment.sh",
            "scripts/verify-bundled-fonts.sh",
            "scripts/verify-webviewer.sh",
        )) {
            val process = try {
                ProcessBuilder("bash", rootProject.file(script).absolutePath, "check")
                    .directory(rootProject.projectDir)
                    .redirectErrorStream(true)
                    .start()
            } catch (error: java.io.IOException) {
                throw GradleException("无法运行 $script：需要 Bash 和 GNU coreutils", error)
            }
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            check(process.waitFor() == 0) { output }
            logger.lifecycle(output)
        }
        // The builders collect the notices of their own dependencies. Android libraries are listed by hand.
        val notices = file("src/main/assets/notices/app.txt").readBytes()
        val lines = notices.decodeToString().lines()
        val unlisted = configurations["releaseRuntimeClasspath"].incoming.resolutionResult.allComponents
            .mapNotNull { (it.id as? org.gradle.api.artifacts.component.ModuleComponentIdentifier)?.group }
            .map { if (it.startsWith("androidx.")) "androidx.*" else it }.toSortedSet()
            .filter { group -> lines.none { it.startsWith("$group ") } }
        check(unlisted.isEmpty()) { "Add the licenses of $unlisted to app/src/main/assets/notices/app.txt" }
        val digest = MessageDigest.getInstance("SHA-256").digest(notices).toHexString()
        check(rootProject.file("scripts/app-notices.sha256").readText().startsWith("$digest ")) {
            "Review app/src/main/assets/notices/app.txt against the upstream licenses, then update scripts/app-notices.sha256"
        }
    }
}

// Pre-resolve external dependencies needed by instrumented tests (including the UTP work action
// resolved only by connectedDebugAndroidTest) without requiring a connected device.
tasks.register("resolveAndroidTestDependencies") {
    doNotTrackState("Resolves external instrumented-test artifacts into the Gradle cache")
    val externalArtifacts = project.objects.fileCollection()
    for (name in listOf(
        "debugAndroidTestCompileClasspath",
        "debugAndroidTestRuntimeClasspath",
        "kotlinCompilerPluginClasspathDebugAndroidTest",
        "androidTestUtil",
        "unified-test-platform-gradle-work-action",
    )) {
        externalArtifacts.from(
            project.configurations.named(name).map { config ->
                config.incoming.artifactView {
                    componentFilter { it is org.gradle.api.artifacts.component.ModuleComponentIdentifier }
                }.files
            }
        )
    }
    doLast {
        logger.lifecycle("Resolved {} external androidTest artifacts.", externalArtifacts.files.size)
    }
}
