plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.lucas.trackme"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.lucas.trackme"
        minSdk = 26
        targetSdk = 34
        versionCode = (project.findProperty("versionCode") as String?)?.toInt() ?: 1  // set by the release workflow
        versionName = project.findProperty("versionName") as String? ?: "dev"
    }
    kotlinOptions { jvmTarget = "17" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
