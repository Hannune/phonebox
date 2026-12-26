plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing: values come from ~/.gradle/gradle.properties or environment variables
// (PHONEBOX_STORE_FILE, PHONEBOX_STORE_PASSWORD, PHONEBOX_KEY_ALIAS, PHONEBOX_KEY_PASSWORD).
// Without them, release builds fall back to the debug key so the project still builds anywhere.
fun signingValue(name: String): String? =
    (project.findProperty(name) as String?) ?: System.getenv(name)

android {
    namespace = "net.oxog.phonebox.deskpanel"
    compileSdk = 35
    ndkVersion = "27.3.13750724"

    defaultConfig {
        applicationId = "net.oxog.phonebox.deskpanel"
        minSdk = 21 // Android 5.0; see CONTRIBUTING.md before changing it
        targetSdk = 35
        versionCode = 118
        versionName = "0.13.30"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += setOf("arm64-v8a", "armeabi-v7a")
        }
        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/jni/whisper/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        val storeFile = signingValue("PHONEBOX_STORE_FILE")
        if (storeFile != null && file(storeFile).exists()) {
            create("release") {
                this.storeFile = file(storeFile)
                storePassword = signingValue("PHONEBOX_STORE_PASSWORD")
                keyAlias = signingValue("PHONEBOX_KEY_ALIAS")
                keyPassword = signingValue("PHONEBOX_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    lint {
        // Unsupported framework calls can crash old phones before the panel opens.
        fatal += "NewApi"
    }

    testOptions {
        // Robolectric needs the app's resources for the renderer-recovery test (#1335)
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            // Robolectric's SDK-jar fetcher (MavenDependencyResolver) ignores Gradle's own
            // dependency cache and resolves its local Maven repo dir from the "maven.repo.local"
            // system property, defaulting to ~/.m2/repository if unset. Pin it under
            // GRADLE_USER_HOME so the downloaded jar survives test runs even when the container's
            // HOME differs from the host user running Gradle (setting "robolectric.dependency.dir"
            // instead switches Robolectric to its *offline* LocalDependencyResolver, which expects
            // the jar to already be there and fails loudly if it isn't).
            it.systemProperty("maven.repo.local", "${project.gradle.gradleUserHomeDir}/robolectric-m2")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.webkit:webkit:1.12.1")
    // FileProvider for the chat attach button's "Take photo" (a private cache file handed to the system camera app)
    implementation("androidx.core:core:1.13.1")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("junit:junit:4.13.2")
    // android.jar's org.json is a stub on the JVM; the real one lets the unit tests build and read JSON
    testImplementation("org.json:json:20240303")
    // Runs MainActivity on the JVM for the WebView renderer-loss regression test (#1335)
    testImplementation("org.robolectric:robolectric:4.14.1")
    // ha-voice widget's STT speed test screen streams mic PCM to the test server over a plain WebSocket, which the
    // Android framework has no client for.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
