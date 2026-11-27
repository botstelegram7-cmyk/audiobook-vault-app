plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.serena.vault"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.serena.vault"
        minSdk = 24
        targetSdk = 34
        versionCode = 4
        versionName = "1.0.3"
        // The single server url the app talks to - baked in at build time so
        // nobody has to type anything. Override per build with
        // -PapiBaseUrl=https://… (CI and local both honour it).
        buildConfigField(
            "String",
            "DEFAULT_API_BASE",
            "\"${(project.findProperty("apiBaseUrl") as String?
                ?: "https://audiobook-vault-app.onrender.com")}\""
        )
    }

    signingConfigs {
        create("release") {
            // The release keystore lives in the repo so every build (local or
            // CI) signs with the SAME key - updates must keep working.
            val keystoreFile = rootProject.file("keystore/vault-release.jks")
            storeFile = keystoreFile
            storePassword = (project.findProperty("vaultStorePass") as String?) ?: "vault2026"
            keyAlias = "vault"
            keyPassword = (project.findProperty("vaultKeyPass") as String?) ?: "vault2026"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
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
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("androidx.fragment:fragment-ktx:1.8.2")

    // playback: ExoPlayer + UI controls + MediaSession (notification controls)
    implementation("androidx.media3:media3-exoplayer:1.3.1")
    implementation("androidx.media3:media3-ui:1.3.1")
    implementation("androidx.media3:media3-session:1.3.1")
    implementation("androidx.media:media:1.7.0")

    // network
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.10.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // images
    implementation("io.coil-kt:coil:2.6.0")
}
