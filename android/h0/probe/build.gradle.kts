plugins {
    id("com.android.application") version "9.5.3"
}

// Native test programs under the identity of an app: no code, no screen. Run them with run-as.
android {
    namespace = "cokacremote.h0.probe"
    compileSdk = 37
    defaultConfig {
        applicationId = "io.github.juuns935.cokacremote.h0probe"
        minSdk = 33
        targetSdk = 37
    }
    packaging.jniLibs.useLegacyPackaging = true
}
