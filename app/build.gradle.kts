plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "io.github.maximum1401.aethereh"
    compileSdk = 35
    ndkVersion = "28.2.13676358"
    defaultConfig {
        applicationId = "io.github.maximum1401.aethereh"
        minSdk = 29
        targetSdk = 35
        versionCode = 10     // هر انتشار تازه: یک عدد بیشتر، و تگ گیت‌هاب v2 ، v3 ...
        versionName = "10"
        ndk { abiFilters += "arm64-v8a" }
    }
    // نسخه‌ی آزمایشی کنار نسخه‌ی اصلی نصب می‌شود
    buildTypes { getByName("debug") { applicationIdSuffix = ".dev"; versionNameSuffix = "-test" } }
    buildFeatures { buildConfig = true }
    externalNativeBuild { ndkBuild { path = file("src/main/jni/Android.mk") } }
    packaging { jniLibs { useLegacyPackaging = true } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies { implementation("androidx.core:core-ktx:1.15.0") }
