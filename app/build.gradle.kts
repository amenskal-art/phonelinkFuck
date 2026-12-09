import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing: your own key from the environment (GitHub secrets), else the
// project's fixed key in keystore/ (so every build installs over the previous one).
val ownKey = System.getenv("IQS_KEYSTORE_FILE")?.takeIf { file(it).exists() }

android {
    namespace = "com.iqscanner.link"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.iqscanner.link"
        minSdk = 26
        targetSdk = 34
        versionCode = 122
        versionName = "1.1.9.4"
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    signingConfigs {
        create("iqs") {
            if (ownKey != null) {
                storeFile = file(ownKey)
                storePassword = System.getenv("IQS_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("IQS_KEY_ALIAS")
                keyPassword = System.getenv("IQS_KEY_PASSWORD")
            } else {
                storeFile = rootProject.file("keystore/iqscanner-link.jks")
                storePassword = "iqscanner-link"
                keyAlias = "iqscanner-link"
                keyPassword = "iqscanner-link"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("iqs")
        }
        debug {
            signingConfig = signingConfigs.getByName("iqs")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // the USB scanner (USB video class): UVCAndroid 1.0.13 with IQScanner Link's patch (uvccamera/README.md)
    implementation(project(":uvccamera"))
    implementation("com.google.zxing:core:3.5.3")                 // reading the PC's pairing code
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")                  // the real org.json in the JVM tests (Android's is a stub there)
}
