import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "io.github.jh_mmm.biliaccelerator"
    compileSdk = 36

    val appVersionCode = 213
    val appVersionName = "2.0.0-fork.1.12"

    defaultConfig {
        applicationId = "io.github.jh_mmm.biliaccelerator"
        minSdk = 26
        targetSdk = 34
        versionCode = appVersionCode
        versionName = appVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    val candidateKeystore = file("release.jks").takeIf { it.exists() && it.length() > 0L }
        ?: file("signing/release.jks").takeIf { it.exists() && it.length() > 0L }
    val envStorePass = System.getenv("KEYSTORE_PASSWORD")
    val envKeyAlias = System.getenv("KEY_ALIAS")
    val envKeyPass = System.getenv("KEY_PASSWORD")

    val hasReleaseCredentials = candidateKeystore != null &&
        !envStorePass.isNullOrBlank() &&
        !envKeyAlias.isNullOrBlank()

    if (hasReleaseCredentials) {
        signingConfigs.create("release") {
            storeFile = candidateKeystore
            storePassword = envStorePass
            keyAlias = envKeyAlias
            keyPassword = envKeyPass.takeUnless { it.isNullOrBlank() } ?: envStorePass
        }
    } else {
        gradle.taskGraph.whenReady {
            if (hasTask(":app:assembleRelease") || hasTask(":app:bundleRelease") || hasTask("assembleRelease")) {
                throw GradleException(
                    "Release build aborted: Keystore file or environment credentials (KEYSTORE_PASSWORD, KEY_ALIAS) are missing. " +
                    "Debug key fallback in release builds is prohibited."
                )
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfigs.findByName("release")?.let {
                signingConfig = it
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
        ignoreWarnings = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources {
            excludes += "DebugProbesKt.bin"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        optIn.add("androidx.compose.material3.ExperimentalMaterial3Api")
    }
}

dependencies {
    compileOnly("io.github.libxposed:api:101.0.0")
    implementation("io.github.libxposed:interface:101.0.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    val composeBom = platform("androidx.compose:compose-bom:2024.09.03")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")

    testImplementation("junit:junit:4.13.2")
}
