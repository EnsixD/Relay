plugins {
    alias(libs.plugins.library)
    alias(libs.plugins.android)
    alias(libs.plugins.compose)
}

android {
    namespace = "ru.relay.design"
    compileSdk = 36
    sourceSets["main"].res.srcDir("../../typography")
    defaultConfig {
        minSdk = 28
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
}
kotlin {
    jvmToolchain(21)
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    implementation(libs.activity)
    implementation(libs.coroutines)
    implementation(platform(libs.bom))
    implementation(libs.ui)
    implementation(libs.material)
    implementation(libs.animation)
}
