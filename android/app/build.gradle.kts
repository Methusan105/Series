plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ai.particle.series"
    compileSdk = 34

    defaultConfig {
        applicationId = "ai.particle.series"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"

    }

    buildTypes {
        release {
            // Debug builds of Compose are janky by nature; the release build is
            // what the app actually runs as. It is signed with the debug key only
            // because no stable keystore is configured yet, which costs an
            // uninstall per update and nothing else.
            ndk {
                // libVLC ships decoders per architecture and the x86 pair is only
                // useful to an emulator; leaving them out halves the download.
                abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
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

}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity:1.9.0")
    // VLC rather than the platform decoder: the library is 10-bit HEVC, which most
    // phones cannot decode at all. libVLC carries its own decoders.
    implementation("org.videolan.android:libvlc-all:3.6.2")
}
