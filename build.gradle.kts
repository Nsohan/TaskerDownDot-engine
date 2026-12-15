import java.io.File

plugins {
    kotlin("jvm") version "2.0.0"
}

group = "com.downdot.engine"
version = "1.0.0"

val sdkRoot = System.getenv("ANDROID_HOME")
    ?: System.getenv("ANDROID_SDK_ROOT")
    ?: (System.getenv("LOCALAPPDATA") + "\\Android\\Sdk")
val androidPlatform = System.getenv("ANDROID_PLATFORM") ?: "36"
val androidJar = File(sdkRoot, "platforms/android-$androidPlatform/android.jar")
if (!androidJar.exists()) {
    throw GradleException("Missing Android SDK jar: ${androidJar.absolutePath}")
}

dependencies {
    compileOnly(files(androidJar))
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.26.5")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

tasks.register<Copy>("collectDeps") {
    from(configurations.runtimeClasspath)
    into(layout.buildDirectory.dir("deps"))
}
