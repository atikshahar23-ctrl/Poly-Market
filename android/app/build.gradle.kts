plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.heavyguard.overlay"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.heavyguard.overlay"
        // 26 is the floor: TYPE_APPLICATION_OVERLAY does not exist below it,
        // and the pre-26 TYPE_PHONE fallback is blocked on most OEM builds.
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"

    }

    // Point the app at the existing Poly Market API. No backend is added by
    // this app; it is a client of that one. Override the debug host without
    // editing this file:
    //   ./gradlew :app:installDebug -PapiBase=http://192.168.1.20:8791

    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildTypes {
        debug {
            val apiBase = (project.findProperty("apiBase") as String?) ?: "https://heavyguard.com"
            buildConfigField("String", "API_BASE_URL", "\"$apiBase\"")
        }
        release {
            buildConfigField("String", "API_BASE_URL", "\"https://heavyguard.com\"")
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // SSE support lives in a separate artifact from okhttp core.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-sse:4.12.0")

    // On-device OCR. Bundled rather than the Play-Services-downloaded variant
    // so the first run works offline instead of silently returning nothing
    // while the model downloads.
    implementation("com.google.mlkit:text-recognition:16.0.1")
}
