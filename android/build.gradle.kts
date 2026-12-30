import java.io.FileInputStream
import java.util.Properties

plugins {
    // AGP 9 has built-in Kotlin support, so no separate kotlin.android plugin.
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.kotlinComposeCompiler)
}

// Shared release signing: lives outside the repo (never committed) at
// ~/signing/keystore.properties + ~/signing/judchiu-release.jks so every
// station (and every build type) produces an identically signed APK.
// Fresh clones without that file fall back to the stock debug keystore.
val sharedSigningDir = File(System.getProperty("user.home"), "signing")
val keystorePropertiesFile = File(sharedSigningDir, "keystore.properties")
val hasSharedSigning = keystorePropertiesFile.exists()
val keystoreProperties = Properties().apply {
    if (hasSharedSigning) {
        FileInputStream(keystorePropertiesFile).use { load(it) }
    }
}

android {
    namespace = "dev.photohub.android"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "dev.photohub.android"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = 2
        versionName = "1.1.0"
    }

    signingConfigs {
        if (hasSharedSigning) {
            create("shared") {
                storeFile = File(sharedSigningDir, "judchiu-release.jks")
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            if (hasSharedSigning) {
                signingConfig = signingConfigs.getByName("shared")
            }
        }
        release {
            isMinifyEnabled = false
            signingConfig = if (hasSharedSigning) {
                signingConfigs.getByName("shared")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    // App sources live under src/androidMain to match the KMP layout of :shared.
    sourceSets["main"].apply {
        manifest.srcFile("src/androidMain/AndroidManifest.xml")
        kotlin.srcDir("src/androidMain/kotlin")
        res.srcDirs("src/androidMain/res")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(compose.runtime)
    implementation(compose.foundation)
    implementation(compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.koin.android)
    implementation(libs.androidx.work.runtime)
}
