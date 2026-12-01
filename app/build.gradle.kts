plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.example.airngeplay"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.example.airngeplay"
        // AudioPlaybackCapture only exists since Android 10.
        minSdk = 29
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

/**
 * Streams a sine wave from the JVM straight to an AirPlay receiver, so the RAOP
 * handshake can be checked without a phone in the loop.
 *
 * `./gradlew :app:runRaopCli --args="Bose-SoundTouch-0752CB.local 1024 5 440"`
 */
tasks.register<JavaExec>("runRaopCli") {
    group = "verification"
    description = "Streams a sine wave to an AirPlay receiver (needs real hardware)."
    mainClass.set("com.example.airngeplay.RaopSenderCli")
    classpath = files(tasks.named<Test>("testDebugUnitTest").map { it.classpath })
}