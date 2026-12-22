plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
dependencies { testImplementation("junit:junit:4.13.2") }
android {
    namespace = "com.lucas.trackme"
    compileSdk = 34
    // the release workflow provides a fixed key, so a new APK installs over the old one
    System.getenv("KEYSTORE_FILE")?.let { k ->
        signingConfigs.getByName("debug") {
            storeFile = file(k); storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = "trackme"; keyPassword = System.getenv("KEYSTORE_PASSWORD")
        }
    }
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
