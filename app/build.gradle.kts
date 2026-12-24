plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "at.oeffimonitor"
    compileSdk = 35

    defaultConfig {
        applicationId = "at.oeffimonitor"
        minSdk = 24          // Android 7
        targetSdk = 34
        // VERSION_CODE setzt die CI (Laufnummer + Offset). Muss bei jedem Release steigen,
        // sonst hält das Tablet die neue Version für älter und aktualisiert nicht.
        val code = (System.getenv("VERSION_CODE") ?: "1").toInt()
        versionCode = code
        versionName = "1.0.$code"
        // Woher das Selbst-Update neue Versionen holt (GitHub-Releases)
        val repo = System.getenv("GITHUB_REPOSITORY") ?: "JohnSweat/oeffi-monitor"
        buildConfigField("String", "UPDATE_REPO", "\"$repo\"")
    }

    buildFeatures {
        buildConfig = true
    }

    // Release-Signatur: Der Schlüssel liegt verschlüsselt in signing/oeffi-monitor.jks.enc.
    // Die CI entschlüsselt ihn mit dem Secret SIGNING_PASSWORD und setzt SIGNING_KEYSTORE.
    // Ohne diese Variablen (lokaler Build) wird mit dem Debug-Schlüssel signiert. Eine solche
    // APK lässt sich NICHT über die Tablet-Version installieren.
    val keystorePath = System.getenv("SIGNING_KEYSTORE")
    val keystorePassword = System.getenv("SIGNING_PASSWORD")
    signingConfigs {
        if (keystorePath != null && keystorePassword != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = keystorePassword
                keyAlias = "oeffimonitor"
                keyPassword = keystorePassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

// Bewusst keine AndroidX-Abhängigkeiten: nur Android-Framework + Kotlin-Stdlib.
// Nur für die Tests am PC, nicht in der App:
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
