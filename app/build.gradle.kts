plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "cc.loglevel.dirlock"
    // compileSdk must be 37.1+ for the AndroidX libraries in the catalog; targetSdk stays 36.
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "cc.loglevel.dirlock"
        minSdk = 26
        targetSdk = 36
        // The release version lives in gradle.properties; the release workflow checks the tag against it.
        versionCode = providers.gradleProperty("dirlock.versionCode").get().toInt()
        versionName = providers.gradleProperty("dirlock.versionName").get()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // The release key never lives in the repository. Signing is configured only when the
    // environment names a keystore; without it `assembleRelease` produces an unsigned APK.
    val keystorePath = providers.environmentVariable("DIRLOCK_KEYSTORE").orNull
    signingConfigs {
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = providers.environmentVariable("DIRLOCK_KEYSTORE_PASSWORD").get()
                keyAlias = providers.environmentVariable("DIRLOCK_KEY_ALIAS").orElse("dirlock").get()
                keyPassword = providers.environmentVariable("DIRLOCK_KEY_PASSWORD")
                    .orElse(providers.environmentVariable("DIRLOCK_KEYSTORE_PASSWORD")).get()
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    // No Google dependency metadata blob in the APK.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.core)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.core.ktx)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.kotlin.test)
}
