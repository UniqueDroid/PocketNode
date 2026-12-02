plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.pocketnode.server"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "com.pocketnode.server"
        minSdk = 31
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        // Appears in measured profiles; the hint "measured with an older engine" compares against it.
        buildConfigField("String", "LITERTLM_VERSION", "\"${libs.versions.litertlm.get()}\"")

        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // Fixed, public debug key: every build (local and CI) has the same signature,
    // updates go without uninstalling and the models are kept. For own use only.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests {
            // android.util.Log & co. return default values in JVM tests instead of throwing.
            isReturnDefaultValues = true
            all { it.useJUnitPlatform() }
        }
    }

    packaging {
        resources {
            excludes += setOf("META-INF/INDEX.LIST", "META-INF/io.netty.versions.properties", "META-INF/{AL2.0,LGPL2.1}")
        }
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.litertlm.android)
    implementation(libs.core.ktx)
    implementation(libs.activity.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.datastore.preferences)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.service)
    implementation(libs.zxing.core)

    testImplementation(kotlin("test-junit5"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    testImplementation(libs.coroutines.test)
}

// Bundled device profiles: profiles/*.json from the repo are copied into the app as assets.
val copyBundledProfiles by tasks.registering(Copy::class) {
    from(rootProject.file("profiles")) { include("*.json") }
    into(layout.buildDirectory.dir("generated/profileAssets/profiles"))
}

android.sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/profileAssets").get().asFile)

tasks.named("preBuild") { dependsOn(copyBundledProfiles) }
