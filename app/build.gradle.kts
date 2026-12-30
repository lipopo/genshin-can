plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.teyvat.companion"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.teyvat.companion"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            // Keep the signed personal install and its data when a different machine builds the test APK.
            if (providers.gradleProperty("farmerPad").orNull == "true") {
                applicationIdSuffix = ".field"
                sourceSets.getByName("debug").res.srcDir("src/farmerPad/res")
            }
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            providers.gradleProperty("deviceFrames").orNull?.let { directory ->
                val frames = rootProject.file(directory)
                it.systemProperty("deviceFrames", frames.absolutePath)
                it.inputs.dir(frames)
            }
            providers.gradleProperty("touchHudDir").orNull?.let { directory ->
                val dir = rootProject.file(directory)
                it.systemProperty("touchHudDir", dir.absolutePath)
                it.inputs.dir(dir)
            }
            providers.gradleProperty("combatPolicyDir").orNull?.let { directory ->
                val dir = rootProject.file(directory)
                it.systemProperty("combatPolicyDir", dir.absolutePath)
                it.inputs.dir(dir)
            }
            providers.gradleProperty("v9ParityDir").orNull?.let { directory ->
                val dir = rootProject.file(directory)
                it.systemProperty("v9ParityDir", dir.absolutePath)
                it.inputs.dir(dir)
            }
            it.systemProperty("runLiveApiTests", System.getProperty("runLiveApiTests") ?: "false")
            it.testLogging {
                showStandardStreams = true
            }
        }
    }
}

dependencies {
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.navigation.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.androidx.security.crypto)

    implementation(libs.okhttp)
    implementation(libs.retrofit)
    implementation(libs.retrofit.kotlinx.serialization)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)

    implementation(libs.zxing.core)
    implementation(libs.coil.compose)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core.ktx)
}
