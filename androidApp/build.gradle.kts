import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Release signing from keystore.properties in the repo root (gitignored; keys storeFile,
// storePassword, keyAlias, keyPassword). Without it, release builds use the debug key.
val keystoreProperties = rootProject.file("keystore.properties").takeIf { it.exists() }?.let { file ->
    Properties().apply { file.inputStream().use { load(it) } }
}

android {
    namespace = "com.macle.royaleassist"
    compileSdk = 37

    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        applicationId = "com.macle.royaleassist"
        minSdk = 26
        targetSdk = 35
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toInt() ?: 4
        versionName = "2.3"

        ndk {
            // Tesseract ships native libs; phones are arm64, the emulator is x86_64.
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    signingConfigs {
        // CI provides one permanent key, so a new APK installs over the old one.
        System.getenv("SIGNING_KEYSTORE")?.let { path ->
            getByName("debug") {
                storeFile = file(path)
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
        if (keystoreProperties != null) {
            create("release") {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    sourceSets {
        // Sample crops for the DebugActivity harness: bundle only with -PwithSamples.
        if (providers.gradleProperty("withSamples").isPresent) {
            getByName("debug").assets.directories.add("../samples")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    androidResources {
        noCompress += "traineddata"
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":shared"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.savedstate)

    // Compose (runtime, foundation, ui, material3) and Coil come from :shared (Compose
    // Multiplatform, which resolves to the Jetpack Compose artifacts on Android).

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.play.services)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.mlkit.text.latin)
    implementation(libs.mlkit.text.chinese)
    implementation(libs.mlkit.text.japanese)
    implementation(libs.mlkit.text.korean)
    implementation(libs.mlkit.text.devanagari)
    implementation(libs.play.services.base)
    implementation(libs.tesseract4android)

    testImplementation(libs.junit)

    // Nickname recognition bench, run on an emulator by .github/workflows/nick-bench.yml
    androidTestImplementation(libs.junit)
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}

// Bench only: the emulator cannot download the models, so bundle them.
if (providers.gradleProperty("bench").isPresent) {
    configurations.configureEach {
        resolutionStrategy.dependencySubstitution {
            for (s in listOf("", "-chinese", "-japanese", "-korean", "-devanagari")) {
                substitute(module("com.google.android.gms:play-services-mlkit-text-recognition$s"))
                    .using(module("com.google.mlkit:text-recognition$s:16.0.1")).withoutArtifactSelectors()
            }
        }
    }
}
