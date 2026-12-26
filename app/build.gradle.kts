plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.dyclean.searchmid"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.dyclean.searchmid"
        minSdk = 26
        targetSdk = 36
        versionCode = 47
        versionName = "7.0.2"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    val keystoreFile = rootProject.file("debug.keystore")
    signingConfigs {
        if (keystoreFile.exists()) {
            create("compat") {
                storeFile = keystoreFile
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = if (keystoreFile.exists()) {
                signingConfigs.getByName("compat")
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        create("fastRelease") {
            initWith(getByName("release"))
            isMinifyEnabled = false
            isShrinkResources = false
            isCrunchPngs = false
            isDebuggable = false
            matchingFallbacks += listOf("release")
        }
        debug {
            isMinifyEnabled = false
            if (keystoreFile.exists()) {
                signingConfig = signingConfigs.getByName("compat")
            }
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

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/versions/**"
            )
        }
    }
}

dependencies {
    compileOnly(libs.xposed.api)
    implementation(libs.dexkit)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.graphics.shapes)
}

configurations.configureEach {
    resolutionStrategy.eachDependency {
        val group = requested.group
        val name = requested.name
        if (group == "androidx.compose.animation" ||
            group == "androidx.compose.foundation" ||
            group == "androidx.compose.runtime" ||
            group == "androidx.compose.ui" ||
            (group == "androidx.compose.material" && (name == "material" || name.startsWith("material-ripple")))
        ) {
            useVersion("1.12.0")
            because("Match local Android SDK 37.0 while keeping Compose BOM 2026.12.00 + Material3 1.5.0")
        }
    }
}
