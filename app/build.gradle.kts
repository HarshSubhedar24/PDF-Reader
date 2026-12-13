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
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("androidx.pdf:pdf-viewer-fragment:1.0.0-beta01")
    implementation("androidx.pdf:pdf-ink:1.0.0-beta01")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.6.2")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    implementation("com.google.android.material:material:1.13.0")
}
