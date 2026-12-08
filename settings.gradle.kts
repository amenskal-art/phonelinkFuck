pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "IQScannerLink"
include(":app")
// UVCAndroid 1.0.13, patched for IQScanner Link (uvccamera/README.md)
include(":uvccamera")
