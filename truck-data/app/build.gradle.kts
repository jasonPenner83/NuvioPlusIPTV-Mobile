// Truck Data: a small Android Auto app that lists every vehicle value aa-proxy-rs sees.
// Standalone Gradle project (not part of the Nuvio build). Built by .github/workflows/truck-data.yml.
plugins {
    id("com.android.application") version "9.2.1"
}

android {
    namespace = "com.jason.truckdata"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.jason.truckdata"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    signingConfigs {
        // One fixed, committed key so every build installs over the last one.
        getByName("debug") {
            storeFile = file("../../ci/nuvio-auto/debug.keystore")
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
}

dependencies {
    implementation("androidx.car.app:app:1.7.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
