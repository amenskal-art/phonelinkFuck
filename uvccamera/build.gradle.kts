// UVCAndroid 1.0.13 (github.com/shiyinghan/UVCAndroid, tag 1.0.13, commit 6018c7f), its
// libuvccamera module built here with IQScanner Link's patch (see README.md): the USB
// video transfers sized per host, frames to the app only, the USB and decoder threads'
// priorities.  The build is the library's own (ndk-build, its Android.mk files), with the
// NDK of its release (r26) and the app's ABIs.

plugins {
    id("com.android.library")
}

android {
    namespace = "com.serenegiant.uvccamera"
    compileSdk = 35
    ndkVersion = "26.3.11579264"

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    externalNativeBuild {
        ndkBuild {
            path = file("src/main/jni/Android.mk")
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    // as the published 1.0.13 (these came into the app with it before)
    implementation("androidx.core:core:1.13.1")
    implementation("androidx.legacy:legacy-support-v4:1.0.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.annotation:annotation:1.8.0")
    implementation("cn.hutool:hutool-core:5.8.35")
}
