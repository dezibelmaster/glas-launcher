plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "de.glas.launcher"
    compileSdk = 35

    defaultConfig {
        applicationId = "de.glas.launcher"
        minSdk = 25
        targetSdk = 35
        versionCode = 63
        versionName = "2.61"
    }

    // One fixed key for every build, so updates install over earlier versions
    signingConfigs {
        create("glas") {
            storeFile = rootProject.file("keystore/glas-launcher.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("glas")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("glas")
        }
    }

    buildFeatures {
        aidl = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // Talks to the TV's own debugging port, to switch the Google TV home screen on and off
    implementation("dev.mobile:dadb:1.2.10")
    // QR code for "Einstellen per Handy"
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
    // TLS 1.3 with key export on the computer, as Android has it built in
    testImplementation("org.conscrypt:conscrypt-openjdk-uber:2.5.2")
}

// APK named with its version, e.g. GlasLauncher-2.25.apk
@Suppress("DEPRECATION")
android.applicationVariants.all {
    outputs.all {
        (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName = "GlasLauncher-$versionName.apk"
    }
}
