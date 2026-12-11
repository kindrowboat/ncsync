import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The Android app: the screens, the stored sign-in and (later) the workers
// that run the engine. The sync logic itself lives in :engine.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

android {
    namespace = "town.kind.ncsync"
    compileSdk = 36

    defaultConfig {
        applicationId = "town.kind.ncsync"
        minSdk = 30
        targetSdk = 36
        versionCode = 3
        versionName = "0.3"
        manifestPlaceholders["appLabel"] = "ncsync"
    }

    // The dev key signs Ko-op's own everyday app, so any of their machines can build an update to it.
    // It never goes in the repo: the keystore's path and passwords come from Gradle properties
    // (~/.gradle/gradle.properties) or environment variables. Without them, the dev APK is unsigned.
    fun devSetting(name: String): String? =
        providers.gradleProperty("ncsync.dev.$name").orNull
            ?: System.getenv("NCSYNC_DEV_" + name.replace(Regex("([A-Z])"), "_$1").uppercase())
    val devKeystore = devSetting("keystore")
    signingConfigs {
        if (devKeystore != null) create("dev") {
            storeFile = file(devKeystore)
            storePassword = devSetting("storePassword")
            keyAlias = devSetting("keyAlias") ?: "ncsync-dev"
            keyPassword = devSetting("keyPassword") ?: storePassword
        }
    }

    // Three apps, each with its own data and sign-in, so they install side by side:
    // - release (town.kind.ncsync): the published app, not debuggable, signed by scripts/release.sh.
    // - dev (.dev): Ko-op's everyday app. The release build with debugging on and detailed logs,
    //   signed with the shared dev key.
    // - debug (.debug): for trying unfinished work.
    buildTypes {
        release {
            buildConfigField("boolean", "DETAILED_LOGS", "false")
        }
        create("dev") {
            initWith(getByName("release"))
            applicationIdSuffix = ".dev"
            // Not debuggable (37): a debuggable build runs the plan step about 20x slower (11.7 s vs 0.6 s on the
            // whole server), so dev timings mislead. Detailed logs stay on; run-as and the debugger need the debug build.
            manifestPlaceholders["appLabel"] = "ncsync dev"
            buildConfigField("boolean", "DETAILED_LOGS", "true")
            signingConfig = signingConfigs.findByName("dev")
            matchingFallbacks += "release"
        }
        debug {
            applicationIdSuffix = ".debug"
            manifestPlaceholders["appLabel"] = "ncsync debug"
            buildConfigField("boolean", "DETAILED_LOGS", "true")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }

    // Leave out AGP's encrypted dependency report (readable only by Google);
    // IzzyOnDroid and F-Droid ask for this.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    // Android has org.json built in; the engine's copy would clash with it.
    implementation(project(":engine")) { exclude(group = "org.json", module = "json") }
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation(platform("androidx.compose:compose-bom:2025.05.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")

    implementation("androidx.room:room-runtime:2.7.1")
    implementation("androidx.room:room-ktx:2.7.1")
    ksp("androidx.room:room-compiler:2.7.1")
    implementation("androidx.work:work-runtime-ktx:2.10.1")
}
