import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val enableAbiSplits = providers.gradleProperty("splitApks").orNull == "true"
val skipRustBuild = providers.gradleProperty("skipRust").orNull == "true"
val generatedJniLibsDir = layout.buildDirectory.dir("generated/jniLibs")

val keystoreProps = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.isFile) {
        file.inputStream().use(::load)
    }
}

fun releaseConfigValue(propKey: String, envKey: String): String? =
    keystoreProps.getProperty(propKey)?.takeIf { it.isNotBlank() }
        ?: providers.environmentVariable(envKey).orNull?.takeIf { it.isNotBlank() }

val releaseKeystoreFile = releaseConfigValue("storeFile", "KEYSTORE_FILE")
    ?.let { rootProject.file(it) }
    ?.takeIf { it.isFile }

android {
    namespace = "dev.cplusdroid.screenshot"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.cplusdroid.screenshot"
        // AccessibilityService.takeScreenshot() was added in Android 11.
        minSdk = 30
        targetSdk = 36
        versionCode = 6
        versionName = "2.4.0"

        if (!enableAbiSplits) {
            ndk {
                abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            }
        }
    }

    if (enableAbiSplits) {
        splits {
            abi {
                isEnable = true
                reset()
                include("arm64-v8a", "armeabi-v7a")
                isUniversalApk = true
            }
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("full") {
            dimension = "distribution"
            proguardFile("proguard-full.pro")
        }
        create("foss") {
            dimension = "distribution"
        }
    }

    signingConfigs {
        create("release") {
            if (releaseKeystoreFile != null) {
                storeFile = releaseKeystoreFile
                storePassword = releaseConfigValue("storePassword", "KEYSTORE_PASSWORD")
                keyAlias = releaseConfigValue("keyAlias", "KEY_ALIAS")
                keyPassword = releaseConfigValue("keyPassword", "KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (releaseKeystoreFile != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = true
        aidl = true
    }

    sourceSets.getByName("main") {
        jniLibs.srcDir(generatedJniLibsDir)
    }
}

val buildRustNative by tasks.registering(Exec::class) {
    onlyIf { !skipRustBuild }
    val crateDir = rootProject.file("rust/snapflow-native")
    val outDir = generatedJniLibsDir.get().asFile
    inputs.file(File(crateDir, "Cargo.toml"))
    inputs.file(File(crateDir, "build.rs"))
    inputs.dir(File(crateDir, "src"))
    inputs.file(rootProject.file("scripts/build-rust-android.sh"))
    val lockFile = File(crateDir, "Cargo.lock")
    if (lockFile.isFile) {
        inputs.file(lockFile)
    }
    val toolchainFile = rootProject.file("rust-toolchain.toml")
    if (toolchainFile.isFile) {
        inputs.file(toolchainFile)
    }
    outputs.dir(outDir)
    commandLine(
        "bash",
        rootProject.file("scripts/build-rust-android.sh").absolutePath,
        outDir.absolutePath
    )
}

tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }.configureEach {
    dependsOn(buildRustNative)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("com.google.zxing:core:3.5.3")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    "fullImplementation"("com.google.mlkit:text-recognition-chinese:16.0.1")
    testImplementation("junit:junit:4.13.2")
}
