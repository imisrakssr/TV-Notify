import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val ciRun: Int = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toIntOrNull() ?: 1
val appVersion: String = "1.0.${(ciRun - 1).coerceAtLeast(0)}"

android {
    namespace = "com.israk.tvnotify"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.israk.tvnotify"
        minSdk = 26
        targetSdk = 35
        versionCode = ciRun
        versionName = appVersion
    }

    signingConfigs {
        create("release") {
            storeFile = file("tvnotify.keystore")
            storePassword = "tvnotify123"
            keyAlias = "tvnotify"
            keyPassword = "tvnotify123"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        resources {
            excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "META-INF/DEPENDENCIES", "META-INF/INDEX.LIST", "**/*.kotlin_builtins")
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // QR code drawn on the TV (encoder only)
    implementation("com.google.zxing:core:3.5.3")
    // QR scanning on the phone through Google Play services: no camera permission, almost no APK size
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
}
