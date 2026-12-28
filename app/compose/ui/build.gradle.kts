import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask

plugins {
    kotlin("multiplatform")
    id("com.android.library")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
}

// One source directory for both Android and desktop. No generated files in the
// checkout: switching editions invalidates Kotlin inputs even in a reused build dir.
val lunarisEdition = providers.gradleProperty("lunaris.edition").orElse("standard").get()
require(lunarisEdition in setOf("standard", "lite")) { "Unknown lunaris.edition: $lunarisEdition" }

kotlin {
    jvmToolchain(17)
    androidTarget()
    jvm("desktop")

    sourceSets {
        commonMain.get().kotlin.srcDir("src/editions/$lunarisEdition/kotlin")
        commonMain.dependencies {
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
            implementation(compose.components.resources)
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
        }
        commonTest.dependencies { implementation(kotlin("test")) }
        val jvmMain by creating {
            dependsOn(commonMain.get())
            dependencies { implementation("com.google.zxing:core:3.5.3") }
        }
        androidMain.get().dependsOn(jvmMain)
        // Authoring sources are available only on the test classpath, never in the app.
        val desktopTest by getting {
            resources.srcDir(providers.environmentVariable("LUNARIS_ATLAS_FIXTURES").orNull
                ?: rootProject.projectDir.resolve("../../assets/panorama-packs/src").absolutePath)
        }
        val desktopMain by getting {
            dependsOn(jvmMain)
            dependencies {
                implementation(compose.desktop.currentOs)
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
            }
        }
    }
}

android {
    namespace = "dev.sever.client.ui"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

compose.resources { packageOfResClass = "dev.sever.client.resources" }

compose.desktop {
    application {
        from(kotlin.targets["desktop"])
        mainClass = "dev.sever.client.DesktopKt"
        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            packageName = "LunarisClient"
            packageVersion = providers.gradleProperty("lunaris.version").get()
            description = "Lunaris client"
            modules("jdk.unsupported", "java.logging", "java.management", "java.naming")
            appResourcesRootDir.set(layout.buildDirectory.dir("installer-resources"))
            windows {
                iconFile.set(layout.buildDirectory.file("installer-resources/common/lunaris.ico"))
                upgradeUuid = "5E870B14-0C5D-4EA7-AEF2-F4585DDDCBED"
                perUserInstall = true
                dirChooser = true
                menu = true
                shortcut = true
            }
        }
    }
}

// Do not let jpackage clean a previous run's directory (Windows may still hold its
// MSI open). Only the installer task moves; shared runtime, app image and resources
// retain their usual paths and up-to-date behavior. This is passed by build.ps1.
providers.gradleProperty("lunaris.msiRunId").orNull?.let { id ->
    require(Regex("[a-f0-9]{32}").matches(id)) { "Invalid MSI build run ID" }
    // Compose creates/configures its concrete packaging tasks at the end of project
    // evaluation. Attach to the named task AFTER that convention has been applied.
    afterEvaluate {
        tasks.named<AbstractJPackageTask>("packageMsi").configure {
            destinationDir.set(layout.buildDirectory.dir("compose/isolated-msi/$id"))
        }
    }
}

// jpackage must rebuild the MSI when the bundled backend or cores change.
tasks.matching { it.name == "packageMsi" }.configureEach {
    inputs.dir(layout.buildDirectory.dir("installer-resources"))
}
