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
        versionCode = 1
        versionName = "0.1"
        manifestPlaceholders["appLabel"] = "ncsync"
    }

    // Debug builds install next to a release, with their own data and sign-in,
    // so trying a change never means uninstalling the real app.
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            manifestPlaceholders["appLabel"] = "ncsync debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }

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
