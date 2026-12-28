plugins {
    id("com.android.application") version "9.5.3"
}

android {
    namespace = "cokacremote.host"
    compileSdk = 37

    defaultConfig {
        applicationId = providers.gradleProperty("hostApplicationId").get()
        minSdk = 33
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            // Tablets and phones, and the emulator that the tests run on.
            abiFilters += setOf("arm64-v8a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                // Sound and encryption are too slow without optimization, in a debug APK as well.
                arguments += "-DCMAKE_BUILD_TYPE=Release"
                targets += "cokachost"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path("src/main/cpp/CMakeLists.txt")
        }
    }

    lint {
        warningsAsErrors = true
        // New versions come out without a change here; they must not break the build.
        disable += setOf("AndroidGradlePluginVersion", "GradleDependency", "NewerVersionAvailable", "OldTargetApi")
    }

    // The page is the repository's own web viewer.
    sourceSets["main"].assets.directories += "../../web"

    // On its own because the tests of the viewer app make certificates with it too.
    sourceSets["main"].kotlin.directories += "src/certificate"
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20261213") // Android's own is not there in tests without a device.
    androidTestImplementation("androidx.test:core:1.7.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
