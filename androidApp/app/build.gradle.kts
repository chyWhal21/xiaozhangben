import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.isFile) {
        keystorePropertiesFile.inputStream().use { load(it) }
    }
}
val signingKeys = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
val hasSigningConfig = signingKeys.all {
    !keystoreProperties.getProperty(it).isNullOrBlank()
} && rootProject.file(keystoreProperties.getProperty("storeFile")).isFile

android {
    namespace = "com.xiaozhangben.ledger"
    compileSdk = 34

    /*
     * versionCode was restarted at 100 for the current release line.
     * Signing credentials are read from androidApp/keystore.properties, which is
     * ignored by Git. See keystore.properties.example; never commit a keystore.
     */
    signingConfigs {
        if (hasSigningConfig) {
            create("xzb") {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    defaultConfig {
        applicationId = "com.xiaozhangben.ledger"
        minSdk = 24
        targetSdk = 34
        versionCode = 560
        versionName = "6.0.0-dev6"
    }

    buildTypes {
        debug {
            if (hasSigningConfig) signingConfig = signingConfigs.getByName("xzb")
        }
        release {
            isMinifyEnabled = false
            if (hasSigningConfig) signingConfig = signingConfigs.getByName("xzb")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        viewBinding = true
    }
}


dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
}
