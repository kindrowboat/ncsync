import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// A small command-line tool for the hand-run server tests. Not part of the app.
plugins {
    kotlin("jvm")
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":engine"))
}

application {
    mainClass.set("town.kind.ncsync.devcli.MainKt")
    applicationName = "ncsync-dev"
}
