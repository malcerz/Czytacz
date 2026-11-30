import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Reverb QNN programs on Hugging Face were compiled with QAIRT 2.47.0 (string inside the .pte),
// and react-native-executorch pins the same runtime. The Hexagon skels come from this artifact.
val qnnRuntime = providers.gradleProperty("qnnRuntime").orElse("2.47.0").get()

// Two ExecuTorch runtimes, one APK each:
//  et  = org.pytorch:executorch-android-qnn 1.5.1 from Maven Central,
//  rne = the prebuilt ExecuTorch libraries Software Mansion ships with react-native-executorch
//        (the stack the Reverb QNN programs are published for).
val rneLibsVersion = "0.11.1"
val rneDir = layout.buildDirectory.dir("rne-$rneLibsVersion")

val prepareRneLibs by tasks.registering {
    val out = rneDir
    outputs.dir(out)
    doLast {
        val root = out.get().asFile
        val jni = File(root, "jni/arm64-v8a").apply { mkdirs() }
        for (name in listOf("core", "qnn", "xnnpack")) {
            val tgz = File(root, "$name.tar.gz")
            if (!tgz.exists()) {
                val url = "https://github.com/software-mansion/react-native-executorch/releases/download/v$rneLibsVersion-libs/$name-android-arm64-v8a.tar.gz"
                logger.lifecycle("Pobieranie $url")
                URI(url).toURL().openStream().use { i -> tgz.outputStream().use { i.copyTo(it) } }
            }
            val dir = File(root, name).apply { mkdirs() }
            check(ProcessBuilder("tar", "-xzf", tgz.path, "-C", dir.path).inheritIO().start().waitFor() == 0)
        }
        File(root, "core/executorch.jar").copyTo(File(root, "executorch.jar"), overwrite = true)
        for (name in listOf("core" to "libexecutorch.so", "qnn" to "libqnn_executorch_backend.so", "xnnpack" to "libxnnpack_executorch_backend.so"))
            File(root, "${name.first}/executorch/arm64-v8a/${name.second}").copyTo(File(jni, name.second), overwrite = true)
        // Each backend library carries its own copy of the backend registry. The Java runtime loads only
        // libexecutorch.so, so it must depend on the backends: then their registration resolves to its registry
        // (the same arrangement as org.pytorch:executorch-android-qnn, where libexecutorch.so NEEDS the QNN backend).
        val lib = File(jni, "libexecutorch.so").path
        for (needed in listOf("libqnn_executorch_backend.so", "libxnnpack_executorch_backend.so")) {
            val p = try { ProcessBuilder("patchelf", "--add-needed", needed, lib).inheritIO().start() }
                    catch (e: java.io.IOException) { throw GradleException("Wariant rne wymaga patchelf (pip install patchelf)", e) }
            check(p.waitFor() == 0) { "patchelf nie powiódł się" }
        }
    }
}

android {
    namespace = "pl.czytacz.npu"
    compileSdk = 36

    defaultConfig {
        applicationId = "pl.czytacz.npu"
        minSdk = 30
        targetSdk = 35
        val runNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0
        versionCode = runNumber + 1
        versionName = "0.1.$runNumber-npu"
        buildConfigField("String", "QNN_RUNTIME", "\"$qnnRuntime\"")
        buildConfigField("String", "BUILD_COMMIT", "\"${System.getenv("GITHUB_SHA")?.take(7) ?: "local"}\"")
        ndk { abiFilters += "arm64-v8a" }
    }

    flavorDimensions += "runtime"
    productFlavors {
        create("et") {
            dimension = "runtime"
            buildConfigField("String", "RUNTIME", "\"ExecuTorch 1.5.1 (Maven)\"")
            resValue("string", "app_name", "Reverb NPU (ET)")
        }
        create("rne") {
            dimension = "runtime"
            applicationIdSuffix = ".rne"
            resValue("string", "app_name", "Reverb NPU (RNE)")
            buildConfigField("String", "RUNTIME", "\"ExecuTorch z react-native-executorch $rneLibsVersion\"")
        }
    }
    sourceSets["rne"].jniLibs.srcDir(rneDir.map { it.dir("jni") })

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
        debug { if (hasSigningKey) signingConfig = signingConfigs.getByName("shared") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
    packaging {
        jniLibs {
            // The Hexagon DSP loads the skel libraries by file path, so they must be extracted.
            useLegacyPackaging = true
            pickFirsts += listOf("**/libc++_shared.so", "**/libfbjni.so")
            // Not needed for precompiled HTP context binaries.
            excludes += listOf("**/libQnnDsp*.so", "**/libQnnGpu.so", "**/libQnnHtpV68*.so")
        }
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

tasks.configureEach {
    if (name.startsWith("preRne") || (name.startsWith("merge") && name.contains("Rne") && name.contains("JniLib")))
        dependsOn(prepareRneLibs)
}

dependencies {
    "etImplementation"("org.pytorch:executorch-android-qnn:1.5.1")
    "rneImplementation"(files(rneDir.map { it.file("executorch.jar") }).builtBy(prepareRneLibs))
    implementation("com.qualcomm.qti:qnn-runtime:$qnnRuntime")
    implementation("com.facebook.fbjni:fbjni:0.7.0")
    implementation("com.facebook.soloader:nativeloader:0.10.5")

    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation(platform("androidx.compose:compose-bom:2025.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}

dependencies { testImplementation("junit:junit:4.13.2") }
tasks.withType<Test>().configureEach { System.getenv("REVERB_QNN_PTE")?.let { environment("REVERB_QNN_PTE", it) } }
