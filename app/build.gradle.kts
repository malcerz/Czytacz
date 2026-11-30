import java.net.URI
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// sherpa-onnx (Piper / Supertonic) ships its Android AAR only as a GitHub release asset.
val etVersion = providers.gradleProperty("etVersion").orElse("1.5.1").get()
val etQnn = providers.gradleProperty("etQnn").orElse("false").get().toBoolean()
val etAar = providers.gradleProperty("etAar").orNull
val qnnVersion = providers.gradleProperty("qnnVersion").orElse("2.47.0").get()
val qnnDspArchive = configurations.create("qnnDspArchive") { isTransitive = false; isCanBeConsumed = false }
val qnnAssets = layout.buildDirectory.dir("generated/qnnAssets")
val prepareQnnAssets = tasks.register("prepareQnnAssets") {
    outputs.dir(qnnAssets)
    if (etQnn) inputs.files(qnnDspArchive)
    doLast {
        val root = qnnAssets.get().asFile
        root.deleteRecursively()
        val dir = File(root, "qnn").apply { mkdirs() }
        if (etQnn) {
            ZipFile(qnnDspArchive.singleFile).use { zip ->
                val entries = zip.entries().asSequence().filter { !it.isDirectory && it.name.substringAfterLast('/').matches(Regex("libQnnHtpV73Skel\\.so")) }.toList()
                check(entries.size == 1) { "Expected exactly one Hexagon V73 skeleton in QNN runtime" }
                zip.getInputStream(entries.single()).use { input -> File(dir, "libQnnHtpV73Skel.so").outputStream().use { input.copyTo(it) } }
            }
        }
    }
}
val sherpaVersion = "1.13.7"
val sherpaAar = file("libs/sherpa-onnx-$sherpaVersion.aar")
if (!sherpaAar.exists()) {
    sherpaAar.parentFile.mkdirs()
    val url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$sherpaVersion/sherpa-onnx-$sherpaVersion.aar"
    logger.lifecycle("Pobieranie $url")
    URI(url).toURL().openStream().use { input -> sherpaAar.outputStream().use { input.copyTo(it) } }
}

// One shared ORT library for sherpa and the Java codec API (sherpa 1.13.7 uses ORT 1.27.1).
val sherpaSharedAar = file("libs/sherpa-onnx-$sherpaVersion-shared-ort.aar")
if (!sherpaSharedAar.exists() || sherpaSharedAar.lastModified() < sherpaAar.lastModified()) {
    val temp = file(sherpaSharedAar.path + ".tmp")
    ZipInputStream(sherpaAar.inputStream().buffered()).use { input ->
        ZipOutputStream(temp.outputStream().buffered()).use { output ->
            while (true) {
                val entry = input.nextEntry ?: break
                if (entry.name.endsWith("/libonnxruntime.so")) continue
                output.putNextEntry(ZipEntry(entry.name))
                if (!entry.isDirectory) input.copyTo(output)
                output.closeEntry()
            }
        }
    }
    if (sherpaSharedAar.exists()) check(sherpaSharedAar.delete())
    check(temp.renameTo(sherpaSharedAar))
}
android {
    namespace = "pl.czytacz"
    compileSdk = 36

    defaultConfig {
        applicationId = if (etQnn) "pl.czytacz.qnn" else "pl.czytacz"
        manifestPlaceholders["appLabel"] = if (etQnn) "Czytacz QNN" else "Czytacz"
        minSdk = 28
        targetSdk = 35
        val runNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0
        versionCode = runNumber + 2
        versionName = "0.1.${runNumber + 1}" + if (etQnn) "-qnn-test" else if (etVersion == "1.5.1") "" else "-vk-test"
        buildConfigField("boolean", "ET_QNN", etQnn.toString())
        buildConfigField("String", "ET_VERSION", "\"$etVersion\"")
        buildConfigField("String", "BUILD_COMMIT", "\"${System.getenv("GITHUB_SHA")?.take(7) ?: "local"}\"")
        // Phone build is arm64 only; -Pabis=arm64-v8a,x86_64 adds the emulator ABI.
        ndk { abiFilters += ((project.findProperty("abis") as String?)?.split(",") ?: listOf("arm64-v8a")) }
    }

    // Stały klucz podpisu z sekretów GitHub Actions (te same co w AndroidBrama).
    // Bez nich (lokalnie, PR z forka) build używa domyślnego klucza debug.
    val keystorePath = System.getenv("KEYSTORE_FILE")
    val hasSigningKey = !keystorePath.isNullOrBlank() && file(keystorePath).exists()
    if (hasSigningKey) {
        signingConfigs {
            create("shared") {
                storeFile = file(keystorePath!!)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (hasSigningKey) "shared" else "debug")
        }
        debug {
            if (hasSigningKey) signingConfig = signingConfigs.getByName("shared")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
    if (etQnn) sourceSets["main"].assets.srcDir(qnnAssets)
    packaging {
        jniLibs {
            useLegacyPackaging = true
            // sherpa-onnx and ExecuTorch both bring libc++_shared
            pickFirsts += listOf("**/libc++_shared.so", "**/libfbjni.so")
            if (etQnn) excludes += listOf("**/*Skel.so", "**/libQnnDsp*.so", "**/libQnnGpu.so")
        }
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

if (etQnn) tasks.configureEach {
    if ((name.startsWith("merge") && name.endsWith("Assets")) || name.contains("Lint", ignoreCase = true)) dependsOn(prepareQnnAssets)
}

dependencies {
    implementation(files(sherpaSharedAar))
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.28.0")
    if (etAar != null) implementation(files(etAar))
    else if (etQnn) implementation("org.pytorch:executorch-android-qnn:$etVersion")
    else implementation("org.pytorch:executorch-android-vulkan:$etVersion")
    if (etQnn) {
        implementation("com.qualcomm.qti:qnn-runtime:$qnnVersion")
        add(qnnDspArchive.name, "com.qualcomm.qti:qnn-runtime:$qnnVersion@aar")
    }
    implementation("com.facebook.fbjni:fbjni:0.7.0")
    implementation("com.facebook.soloader:nativeloader:0.10.5")
    implementation("org.apache.commons:commons-compress:1.28.0")

    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation(platform("androidx.compose:compose-bom:2025.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
