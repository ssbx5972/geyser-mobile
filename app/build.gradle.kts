plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.sora.geysermobile"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.sora.geysermobile"
        minSdk = 26
        // 28 on purpose. Android 10+ refuses to exec() anything in the app's home directory, but only for apps
        // targeting API 29 and up; that restriction is what stops the bundled JRE's bin/java from starting (and
        // what makes the in-process JVM fallback necessary). Termux runs Java the same way for the same reason.
        targetSdk = 28
        versionCode = 1
        versionName = (project.findProperty("versionNameOverride") as String?)?.let { "0.1+$it" } ?: "0.1"

        ndk {
            abiFilters += "arm64-v8a"
        }

        // Microsoft (正版) login needs an Azure app registration with "Allow public client flows" enabled.
        // Put its application (client) id in gradle.properties as: msClientId=00000000-0000-0000-0000-000000000000
        buildConfigField(
            "String",
            "MS_CLIENT_ID",
            "\"${project.findProperty("msClientId") ?: System.getenv("MS_CLIENT_ID") ?: ""}\"",
        )
    }

    // CI signs with a keystore from the environment so that successive builds can be installed over each other;
    // without one (local builds) the debug key is used.
    val keystorePath = System.getenv("GEYSER_KEYSTORE")
    signingConfigs {
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("GEYSER_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("GEYSER_KEY_ALIAS")
                keyPassword = System.getenv("GEYSER_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (keystorePath != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    lint {
        // targetSdk 28 is deliberate (see the comment above); this app is sideloaded, so Play's minimum does not
        // apply and must not fail the release build.
        disable += "ExpiredTargetSdkVersion"
        checkReleaseBuilds = false
    }

    // The in-process JVM fallback (jni/jvmbridge.c) is not built by default: it hits a HotSpot JIT crash on
    // java.util.zip under Android. Re-enable externalNativeBuild when that is solved.

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }

    androidResources {
        // The runtime archives are read by the JVM/app itself; compressing them only costs extraction time.
        noCompress += listOf("tar", "gz", "xz", "jar")
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.04.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.11.0")
}
