plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val ksPath = System.getenv("KEYSTORE_PATH")
val ksStorePass = System.getenv("STORE_PASSWORD")
val ksAlias = System.getenv("KEY_ALIAS")
val ksKeyPass = System.getenv("KEY_PASSWORD")
val hasSigning = !ksPath.isNullOrBlank() && !ksStorePass.isNullOrBlank() &&
    !ksAlias.isNullOrBlank()

android {
    namespace = "com.rustmote.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.rustmote.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
        ndk {
            abiFilters.add("arm64-v8a")
        }
    }

    signingConfigs {
        if (hasSigning) {
            create("release") {
                storeFile = file(ksPath!!)
                storeType = "PKCS12"
                storePassword = ksStorePass
                keyAlias = ksAlias
                keyPassword = if (!ksKeyPass.isNullOrBlank()) ksKeyPass else ksStorePass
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

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // GmsBarcodeScanning lives here; the bundled barcode-scanning library
    // is unused by this app and only adds dead native code to the APK.
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
}
