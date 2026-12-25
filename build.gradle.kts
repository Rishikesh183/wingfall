import java.util.Properties

plugins {
    id("com.android.application") version "8.9.2"
    id("org.jetbrains.kotlin.android") version "2.1.20"
}

android {
    namespace = "app.wingfall"
    compileSdk = 35

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions.unitTests {
        isIncludeAndroidResources = true
        all {
            it.maxHeapSize = "1300m"
        }
    }

    buildFeatures { buildConfig = true }

    defaultConfig {
        applicationId = "app.wingfall"
        minSdk = 31
        targetSdk = 35
        versionCode = providers.gradleProperty("wingfallVersionCode").get().toInt()
        versionName = providers.gradleProperty("wingfallVersionName").get()

        // Your laptop's Tailscale address stays in local.properties, out of Git.
        val local = Properties().apply {
            rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use(::load)
        }
        buildConfigField("String", "LAPTOP_URL", "\"${local.getProperty("laptopUrl", "").replace("\"", "")}\"")
    }

    buildTypes {
        release {
            // Keep source archives and Git checkouts reproducible.
            vcsInfo.include = false
        }
        debug {
            versionNameSuffix = "-dev"
        }
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("com.google.mlkit:genai-prompt:1.0.0")
    implementation("com.squareup.okhttp3:okhttp:5.3.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.16")
}
