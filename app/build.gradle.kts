plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ua.c1333.monitor"
    compileSdk = 34

    defaultConfig {
        applicationId = "ua.c1333.monitor"
        minSdk = 26
        targetSdk = 34
        versionCode = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1)
        versionName = "1.0." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
    }

    signingConfigs {
        create("monitor") {
            storeFile = file("monitor.keystore")
            storePassword = "monitor1333"
            keyAlias = "monitor"
            keyPassword = "monitor1333"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("monitor")
        }
        debug {
            signingConfig = signingConfigs.getByName("monitor")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}
