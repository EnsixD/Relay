plugins {
    alias(libs.plugins.library)
}

android {
    namespace = "ru.relay.network"
    compileSdk = 36
    defaultConfig {
        minSdk = 28
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Package the same routing preset and notices as the desktop release.
val sharedAssets = tasks.register<Sync>("sharedAssets") {
    from(rootProject.file("..")) {
        include("LICENSE", "NOTICE.md", "local-hosts.txt", "direct-domains.json")
    }
    from(rootProject.file("../routing")) { include("routing.bin", "*.txt") }
    from(rootProject.file("../icons")) { include("*LICENSE", "SOURCES.md") }
    from(rootProject.file("../docs/Apache-2.0.txt"))
    from(rootProject.file("../docs")) { include("Go-LICENSE", "Go-dependencies.txt") }
    into(layout.buildDirectory.dir("generated/relayAssets"))
}
android.sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/relayAssets"))
tasks.named("preBuild").configure { dependsOn(sharedAssets) }
