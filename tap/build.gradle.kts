plugins {
    alias(libs.plugins.androidLibrary)
}

android {
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    namespace = "net.ankio.tap"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        minSdk = 35

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

}

dependencies {
    // Columbus / TapTap hybrid pipeline: ML inference on device
    implementation(libs.litert)

    implementation(libs.androidx.appcompat)
    implementation(libs.core.ktx)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}
