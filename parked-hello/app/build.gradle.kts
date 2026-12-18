// Parked Hello: the smallest possible Android Auto "parked app" (a normal phone activity that
// Android Auto shows on the car screen while parked, like YouTube). Three flavors differ only in
// android:appCategory, so one install shows which category Android Auto accepts.
plugins {
    id("com.android.application")
}

android {
    namespace = "com.jason.parkedhello"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.jason.parkedhello"
        minSdk = 35 // Android Auto parked apps need Android 15+
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
    }

    signingConfigs {
        getByName("debug") {
            // Same committed key as Nuvio Auto, so updates install over each other.
            storeFile = file("../../ci/nuvio-auto/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    flavorDimensions += "category"
    productFlavors {
        create("video") {
            dimension = "category"
            applicationIdSuffix = ".video"
            resValue("string", "app_name", "Parked Video")
            resValue("string", "category", "video")
        }
        create("game") {
            dimension = "category"
            applicationIdSuffix = ".game"
            resValue("string", "app_name", "Parked Game")
            resValue("string", "category", "game")
        }
        create("plain") {
            dimension = "category"
            applicationIdSuffix = ".plain"
            resValue("string", "app_name", "Parked Plain")
            resValue("string", "category", "none")
        }
    }

    buildFeatures {
        resValues = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
