plugins {
    id("com.android.application")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val repository = rootDir.resolve("../..").canonicalFile
val native = repository.resolve("app/plugins/lunaris-native/android")
val androidAbis = when (val packageType = providers.gradleProperty("lunaris.androidPackage").orElse("arm64").get()) {
    "arm64" -> setOf("arm64-v8a")
    "universal" -> setOf("arm64-v8a", "x86_64")
    else -> error("Unknown lunaris.androidPackage: $packageType")
}
val branding = tasks.register<Copy>("generateLauncherIcon") {
    from(repository.resolve("src/assets/icon_android.png"))
    into(layout.buildDirectory.dir("launcher/drawable-nodpi"))
    rename { "lunaris.png" }
}

android {
    namespace = "dev.sever.client"
    compileSdk = 36
    ndkVersion = "28.2.13676358"
    externalNativeBuild {
        cmake {
            path = native.resolve("src/main/cpp/concord/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    defaultConfig {
        applicationId = "dev.sever.sever_client"
        minSdk = 26
        targetSdk = 36
        versionCode = providers.gradleProperty("lunaris.androidVersionCode").get().toInt()
        versionName = providers.gradleProperty("lunaris.version").get()
        ndk { abiFilters.addAll(androidAbis) }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles("concord-rules.pro")
        }
    }
    sourceSets["main"].apply {
        res.srcDir(native.resolve("src/main/res"))
        res.srcDir(layout.buildDirectory.dir("launcher"))
        assets.srcDir(native.resolve("src/main/assets"))
        jniLibs.srcDir(native.resolve("src/main/jniLibs"))
        jniLibs.srcDir(layout.buildDirectory.dir("rust-jni"))
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
            // Match the exact pinned AAR native bytes during the manual core-version check.
            keepDebugSymbols += "**/libbox.so"
            keepDebugSymbols += setOf("**/libxray.so", "**/liblunaris_mihomo.so", "**/libqwdtt.so")
        }
    }
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") {
        kotlin.srcDir(native.resolve("src/main/java"))
        kotlin.exclude("**/LunarisPlugin.kt")
    }
}

tasks.named("preBuild") { dependsOn(branding) }

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20180813") // Android-compatible JSON for local JVM contract tests
    implementation(project(":ui"))
    testImplementation("com.google.zxing:core:3.5.3") // generates local QR fixtures
    implementation("androidx.activity:activity:1.10.1")
    implementation("org.jetbrains.compose.ui:ui:1.9.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation(files(native.resolve("libs/libbox.aar")))
}
