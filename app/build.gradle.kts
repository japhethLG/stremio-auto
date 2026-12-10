import java.io.File
import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    kotlin("android")
    kotlin("plugin.serialization")
}

// versionCode = the commit count (-PversionCode=N: a test build of another version, e.g. an older one
// to try an update with)
val commits = providers.gradleProperty("versionCode").map { it.toInt() }.orNull ?: runCatching {
    providers.exec { commandLine("git", "rev-list", "--count", "HEAD") }.standardOutput.asText.get().trim().toInt()
}.getOrDefault(1).coerceAtLeast(1)

val keystoreProps = Properties().apply {
    rootProject.file("signing/keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

android {
    namespace = "io.github.stremioauto"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.stremioauto"
        minSdk = 29
        targetSdk = 35
        versionCode = commits
        versionName = "0.$commits"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        testInstrumentationRunnerArguments["clearPackageData"] = "true"
    }

    signingConfigs {
        create("release") {
            val file = keystoreProps.getProperty("storeFile")?.let { rootProject.file(it) }
            if (file != null && file.exists()) {
                storeFile = file
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = false
            val releaseKey = signingConfigs.getByName("release").storeFile
            signingConfig = if (releaseKey != null && releaseKey.exists()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
    }

    testOptions {
        execution = "ANDROIDX_TEST_ORCHESTRATOR"
        animationsDisabled = true
        unitTests.isReturnDefaultValues = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf(
            "META-INF/*.kotlin_module",
            "META-INF/versions/**",
            "META-INF/LICENSE*",
            "META-INF/AL2.0",
            "META-INF/LGPL2.1"
        )
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

tasks.withType<Test>().configureEach {
    System.getProperty("live")?.let { systemProperty("live", it) }
    val origServerFile = rootProject.file("reference/stremio-server/server.js")
    if (origServerFile.exists()) {
        systemProperty("origServer", origServerFile.absolutePath)
    }
    System.getProperty("origServer")?.let { systemProperty("origServer", it) }
    // node for the parity suite: on PATH (CI), else the newest nvm install, else Homebrew's
    val onPath = System.getenv("PATH").orEmpty().split(File.pathSeparator)
        .map { File(it, "node") }.firstOrNull { it.canExecute() }?.absolutePath
    val fromNvm = File(System.getProperty("user.home"), ".nvm/versions/node").listFiles()
        ?.map { File(it, "bin/node") }?.filter { it.canExecute() }?.maxByOrNull { it.parentFile.parentFile.name }?.absolutePath
    val defaultNode = onPath ?: fromNvm ?: listOf("/usr/local/bin/node", "/opt/homebrew/bin/node").firstOrNull { file(it).exists() }
    val nodePath = System.getProperty("nodeBin") ?: defaultNode
    if (nodePath != null) {
        systemProperty("nodeBin", nodePath)
    }
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")

    implementation("androidx.car.app:app:1.7.0")

    // Media3 pinned to 1.9.0 to match org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1
    implementation("androidx.media3:media3-exoplayer:1.9.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.9.0")
    implementation("androidx.media3:media3-ui:1.9.0")
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.coil-kt:coil:2.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation(kotlin("test"))
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("org.json:json:20240303")

    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.4.1")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("androidx.car.app:app-testing:1.7.0") {
        exclude(group = "org.robolectric")
    }
    androidTestImplementation(kotlin("test"))
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    androidTestUtil("androidx.test:orchestrator:1.6.1")
}

tasks.register("copyApk") {
    val apk = layout.buildDirectory.file("outputs/apk/release/app-release.apk")
    val out = rootDir.resolve("StremioAuto.apk")
    doLast {
        apk.get().asFile.copyTo(out, overwrite = true)
    }
}

afterEvaluate {
    tasks.named("assembleRelease") {
        finalizedBy("copyApk")
    }
}
