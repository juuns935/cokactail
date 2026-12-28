plugins {
    id("com.android.application") version "9.5.3"
}

// Throwaway: tries out screen capture and input for a host on Android.
android {
    namespace = "cokacremote.h0"
    compileSdk = 37
    defaultConfig {
        applicationId = "io.github.juuns935.cokacremote.h0"
        minSdk = 33
        targetSdk = 37
    }
}
