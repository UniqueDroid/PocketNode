import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

val runtimeOnlyForRun: Configuration by configurations.creating

application {
    mainClass = "com.pocketnode.server.DevMainKt"
}

tasks.named<JavaExec>("run") {
    classpath += runtimeOnlyForRun
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    api(libs.coroutines.core)
    api(libs.serialization.json)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.cors)
    // Compile-time only: the app bundles litertlm-android (same public API), the desktop run uses litertlm-jvm.
    compileOnly(libs.litertlm.jvm)
    // For the desktop run (:core:run), not for the app.
    "runtimeOnlyForRun"(libs.litertlm.jvm)

    testImplementation(kotlin("test"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.litertlm.jvm)
}

tasks.test {
    useJUnitPlatform()
    // Tests with a real model only run when the variable is set.
    System.getenv("POCKETNODE_TEST_MODEL")?.let { environment("POCKETNODE_TEST_MODEL", it) }
    maxHeapSize = "2g"
}
