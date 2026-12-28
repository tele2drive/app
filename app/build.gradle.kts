plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.tele2drive.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.tele2drive.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        // Universal APK: one file that runs on every common Android CPU.
        ndk { abiFilters += listOf("arm64-v8a") }
        // Filled by CI from https://tele2drive.github.io/api/get (env vars set in the workflow).
        buildConfigField("int", "API_ID", "${System.getenv("T2D_API_ID")?.takeIf { it.isNotBlank() } ?: "0"}")
        buildConfigField("String", "API_HASH", "\"${System.getenv("T2D_API_HASH") ?: ""}\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Debug key so the APK is installable without a keystore. Replace before public release.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        jvmToolchain(17)
        compilerOptions {
            freeCompilerArgs.add("-opt-in=androidx.compose.material3.ExperimentalMaterial3Api")
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // Prebuilt TDLib for Android (replaces the 40-minute source build in CI).
    implementation("io.github.tdlib-android:core:0.1.7")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
}
