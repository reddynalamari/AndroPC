import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("jvm") version "2.2.20"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.20"
    id("org.jetbrains.compose") version "1.8.2"
}

group = "com.andropc"
version = providers.gradleProperty("appVersion").getOrElse("0.1.0")

repositories {
    google()
    mavenCentral()
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.9.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("org.json:json:20240303")
    implementation("net.java.dev.jna:jna:5.14.0")
    implementation("net.java.dev.jna:jna-platform:5.14.0")

    testImplementation("junit:junit:4.13.2")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

compose.desktop {
    application {
        mainClass = "com.andropc.desktop.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.AppImage)
            packageName = "AndroPC"
            val rawVer = providers.gradleProperty("appVersion").getOrElse("0.1.0")
            val parts = rawVer.split('.').map { it.toIntOrNull() ?: 0 }
            // jpackage app-image / Windows PE version accepts 1+.x.y cleanly even when release tag is 0.0.x
            packageVersion = if ((parts.getOrElse(0) { 0 }) < 1) {
                "1.${parts.getOrElse(1) { 0 }}.${parts.getOrElse(2) { 3 }}"
            } else rawVer
            description = "AndroPC - Encrypted Wi-Fi File Transfer"
            vendor = "Shashidhar Reddy"
            copyright = "Copyright 2026 Shashidhar Reddy (Apache 2.0)"

            modules("java.instrument", "java.logging", "java.naming", "jdk.crypto.ec", "jdk.unsupported")

            windows {
                iconFile.set(project.file("src/main/resources/icon.ico"))
                menuGroup = "AndroPC"
                shortcut = true
                perUserInstall = true
                upgradeUuid = "8d3e4f91-7c28-4c4b-9e6a-1f2a3b4c5d6e"
            }
        }
    }
}
