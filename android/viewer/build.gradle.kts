plugins {
    id("com.android.application") version "9.5.3"
}

android {
    namespace = "cokacremote.viewer"
    compileSdk = 37

    defaultConfig {
        applicationId = providers.gradleProperty("viewerApplicationId").get()
        minSdk = 33
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    lint {
        warningsAsErrors = true
        // New versions come out without a change here; they must not break the build.
        disable += setOf("AndroidGradlePluginVersion", "GradleDependency", "NewerVersionAvailable", "OldTargetApi")
    }

    // The tests open the repository's own web viewer, so a change there that breaks this
    // app fails here.
    sourceSets["androidTest"].assets.directories += "../../web"

    // They also connect to hosts with the certificates that the host app makes.
    for (tests in listOf("test", "androidTest")) sourceSets[tests].kotlin.directories += "../host/src/certificate"
}

dependencies {
    implementation("androidx.webkit:webkit:1.18.0")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:core:1.7.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
