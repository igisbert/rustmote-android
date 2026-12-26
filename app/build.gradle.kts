plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.rustmote.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.rustmote.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // GmsBarcodeScanning lives here; the bundled barcode-scanning library
    // is unused by this app and only adds dead native code to the APK.
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
}
