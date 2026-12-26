plugins {
    alias(libs.plugins.application)
    alias(libs.plugins.android)
    alias(libs.plugins.compose)
}

android {
    namespace = "ru.relay.app"
    compileSdk = 36
    defaultConfig {
        minSdk = 28
        applicationId = "ru.relay.app"
        targetSdk = 36
        versionCode = 12
        versionName = "1.2.0"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }
    signingConfigs {
        if (System.getenv("RELAY_KEYSTORE") != null) {
            create("relay") {
                storeFile = file(System.getenv("RELAY_KEYSTORE"))
                storePassword = System.getenv("RELAY_STORE_PASSWORD")
                keyAlias = "relay"
                keyPassword = System.getenv("RELAY_KEY_PASSWORD") ?: storePassword
            }
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("relay")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // The Go executable must be extracted into nativeLibraryDir, with execute permission.
    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/librelaynet.so"
        }
    }
    buildFeatures { compose = true }
}
kotlin {
    jvmToolchain(21)
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    implementation(platform(libs.bom))
    implementation(libs.ui)
    implementation(libs.material)
    implementation(libs.animation)
    implementation(project(":network"))
    implementation(project(":design"))
    implementation(libs.activity)
    implementation(libs.coroutines)
    implementation(libs.viewmodel)
    implementation(libs.lifecycle)
}
