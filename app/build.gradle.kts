plugins {
    id("com.android.application")
}

android {
    namespace = "com.needle.launcher"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.needle.launcher"
        // 30: AccessibilityService.takeScreenshot and typed foreground services.
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "0.2.0"
        // The Cactus engine ships for arm64 (android-arm64); every phone since ~2017.
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    // The model is copied out of the APK on first run; storing it uncompressed
    // makes that a straight copy instead of a 35 MB inflate.
    androidResources { noCompress += listOf("cact", "onnx") }
    // sherpa-onnx's JNI library needs only onnxruntime; its C and C++ API libraries are unused.
    packaging { jniLibs { excludes += listOf("**/libsherpa-onnx-c-api.so", "**/libsherpa-onnx-cxx-api.so") } }

    buildTypes {
        release { isMinifyEnabled = false }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Plain Views, plain threads, platform WebView. One native dependency: sherpa-onnx (Apache-2.0), on-device speech to text.
dependencies {
    implementation(files("libs/sherpa-onnx-2.0.4.aar"))
    testImplementation("junit:junit:4.13.2")
}
