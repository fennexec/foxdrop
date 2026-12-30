import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing key: kept OUTSIDE the repository. keystore.properties (gitignored) or env vars name it:
//   storeFile=/path/foxdrop-release.jks  storePassword=…  keyAlias=foxdrop  keyPassword=…
// Without it, assembleRelease produces an unsigned APK.
val signing = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
    System.getenv("FOXDROP_KEYSTORE")?.let { setProperty("storeFile", it) }
    System.getenv("FOXDROP_KEYSTORE_PASSWORD")?.let { setProperty("storePassword", it); setProperty("keyPassword", it) }
}

val foxdropLicense = tasks.register<Sync>("foxdropLicense") {
    from(rootProject.file("../LICENSE"))
    into(layout.buildDirectory.dir("foxdropLicense"))
}

android {
    namespace = "dev.foxdrop"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.foxdrop"
        minSdk = 29          // Android 10+: MediaStore.Downloads + TLS 1.3
        targetSdk = 35
        versionCode = 11
        versionName = "1.1"
    }
    signingConfigs {
        if (signing.getProperty("storeFile") != null) create("release") {
            storeFile = file(signing.getProperty("storeFile"))
            storePassword = signing.getProperty("storePassword")
            keyAlias = signing.getProperty("keyAlias", "foxdrop")
            keyPassword = signing.getProperty("keyPassword", signing.getProperty("storePassword"))
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfigs.findByName("release")?.let { signingConfig = it }
            vcsInfo { include = false }                    // no git metadata inside the APK
        }
    }
    // the licences of the libraries inside the APK travel with it
    sourceSets["main"].assets.srcDir(rootProject.file("../licenses"))
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("foxdropLicense").get().asFile)
    // no Google-encrypted dependency report inside the APK (only meaningful for the Play Store)
    dependenciesInfo { includeInApk = false; includeInBundle = false }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")   // QR scanner (works offline, no Play Services)
}

tasks.named("preBuild") { dependsOn(foxdropLicense) }
