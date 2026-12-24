import java.util.Properties

plugins {
    id("com.android.application")
    kotlin("android")
}

val privateSigningFile = rootProject.file(".local/signing/keystore.properties")
val privateSigning = Properties().apply {
    if (privateSigningFile.isFile) privateSigningFile.inputStream().use { load(it) }
}

android {
    namespace = "cz.garon.pulselane"
    compileSdk = 36
    defaultConfig {
        applicationId = "cz.garon.pulselane"
        minSdk = 29
        targetSdk = 36
        versionCode = 47
        versionName = "0.31.0"
        ndk { abiFilters += "arm64-v8a" }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    // Android executes the packaged Python/QuickJS ELF files from nativeLibraryDir.
    packaging.jniLibs.useLegacyPackaging = true
    packaging.jniLibs.keepDebugSymbols += setOf("**/libpython.so", "**/libpython.zip.so", "**/libqjs.so")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    signingConfigs {
        if (privateSigningFile.isFile) {
            create("privateLocal") {
                storeFile = rootProject.file(requireNotNull(privateSigning.getProperty("storeFile")))
                storeType = privateSigning.getProperty("storeType", "PKCS12")
                storePassword = privateSigning.getProperty("storePassword")
                keyAlias = privateSigning.getProperty("keyAlias")
                keyPassword = privateSigning.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("privateLocal")
        }
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

dependencies {
    implementation(project(":core"))
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
