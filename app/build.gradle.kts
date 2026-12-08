plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

/* Release signing: read from ~/.gradle/gradle.properties (never from the project), see SIGNING.txt */
val mythosStore = providers.gradleProperty("MYTHOS_KEYSTORE").orNull
val mythosAlias = providers.gradleProperty("MYTHOS_KEY_ALIAS").orNull
val mythosPass = providers.gradleProperty("MYTHOS_KEYSTORE_PASSWORD").orNull
val hasKey = mythosStore != null && mythosAlias != null && mythosPass != null && file(mythosStore).exists()

android {
    namespace = "com.cyborgsystems.bluechip.mythosui"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.cyborgsystems.bluechip.mythosui"
        minSdk = 26
        targetSdk = 34
        versionCode = 916
        versionName = "0.9.16"
    }

    buildFeatures { buildConfig = true }       // BuildConfig.DEBUG: WebView debugging and logging only in debug

    signingConfigs {
        if (hasKey) create("release") {
            storeFile = file(mythosStore!!)
            storePassword = mythosPass
            keyAlias = mythosAlias
            keyPassword = mythosPass           // PKCS12: one password for store and key
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (hasKey) signingConfigs.getByName("release") else null
        }
        debug {
            isDebuggable = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

/* APK names: MythosUI-<version>.apk (release), MythosUI-<version>-debug.apk */
android.applicationVariants.all {
    val v = this
    outputs.all {
        (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName =
            "MythosUI-${v.versionName}" + (if (v.buildType.name == "debug") "-debug" else "") + ".apk"
    }
}

/* a release without the key would be unsigned: refuse instead */
tasks.configureEach {
    if (name == "assembleRelease" || name == "packageRelease") doFirst {
        if (!hasKey) throw GradleException("No release signing key configured - see SIGNING.txt")
    }
}

dependencies {
    implementation("com.github.mik3y:usb-serial-for-android:3.8.1")
}
