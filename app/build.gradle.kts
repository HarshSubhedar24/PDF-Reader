plugins {
    id("com.android.application") version "9.2.1"
}

android {
    namespace = "com.personal.pdfreader"
    compileSdk = 36
    compileSdkExtension = 19

    defaultConfig {
        applicationId = "com.personal.pdfreader"
        minSdk = 28
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        // AGP 9.2.1 crashes in AndroidX Fragment's UAST detector when inspecting Activity subclasses.
        disable += listOf("FragmentAddMenuProvider", "FragmentBackPressedCallback", "FragmentLiveDataObserve")
    }

    if (providers.gradleProperty("stillreadIsolatedInstall").isPresent) {
        buildTypes.named("debug") { applicationIdSuffix = ".verification" }
    }
}

dependencies {
    implementation("androidx.camera:camera-camera2:1.5.3")
    implementation("androidx.camera:camera-lifecycle:1.5.3")
    implementation("androidx.camera:camera-view:1.5.3")
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-devanagari:16.0.1")
    implementation("com.google.mediapipe:tasks-genai:0.10.29")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("androidx.pdf:pdf-viewer-fragment:1.0.0-beta01")
    implementation("androidx.pdf:pdf-ink:1.0.0-beta01")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.6.2")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    implementation("com.google.android.material:material:1.13.0")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
