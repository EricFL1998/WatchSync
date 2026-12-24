plugins {
    id("com.android.application") version "9.4.1"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.20"
}

android {
    namespace = "io.github.watchsync"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "io.github.ericfl1998.watchsync"
        minSdk = 33
        targetSdk = 36
        versionCode = 79
        versionName = "0.10.2"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    signingConfigs.getByName("debug") {
        storeFile = rootProject.file(
            providers.environmentVariable("WATCHSYNC_DEBUG_KEYSTORE")
                .orElse("build/watchsync-debug.keystore").get()
        )
        enableV4Signing = false
    }
}

dependencies {
    implementation(files("libs/hypermodes-sdk.aar"))
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("io.github.libxposed:service:102.0.0")
    implementation("androidx.activity:activity-compose:1.12.4")
    val miuix = "0.9.5-rc03"
    implementation("top.yukonga.miuix.kmp:miuix-ui-android:$miuix")
    implementation("top.yukonga.miuix.kmp:miuix-preference-android:$miuix")
    implementation("top.yukonga.miuix.kmp:miuix-glass-android:$miuix")
    implementation("top.yukonga.miuix.kmp:miuix-blur-android:$miuix")
    implementation("top.yukonga.miuix.kmp:miuix-material-android:$miuix")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
