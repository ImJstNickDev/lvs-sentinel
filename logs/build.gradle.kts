plugins {
    id("com.android.application")
}

// LVS Logs: gives Sentinel the full system log (M7). It runs as the "system" user, so it must
// be signed with the platform key of the tablet's image (for the current GSI, the public AOSP
// test key). Keep the key outside the repository:
//   LVS_PLATFORM_KEYSTORE=/path/to/platform.p12   LVS_PLATFORM_KEYSTORE_PASS_FILE=/path/to/platform.pass
fun setting(name: String): String? =
    providers.gradleProperty(name).orNull ?: providers.environmentVariable(name).orNull

android {
    namespace = "org.lvs.logs"
    compileSdk = 36

    defaultConfig {
        applicationId = "org.lvs.logs"
        minSdk = 34
        targetSdk = 34
        versionCode = 7
        versionName = "1.5.0"
    }

    val keystore = setting("LVS_PLATFORM_KEYSTORE")
    signingConfigs {
        if (keystore != null) {
            create("platform") {
                storeFile = file(keystore)
                storeType = "PKCS12"
                val pass = setting("LVS_PLATFORM_KEYSTORE_PASS_FILE")?.let { file(it).readText().trim() }
                storePassword = pass
                keyPassword = pass
                keyAlias = "platform"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            if (keystore != null) signingConfig = signingConfigs.getByName("platform")
        }
    }

    packaging {
        resources.excludes += setOf("META-INF/**", "kotlin/**", "DebugProbesKt.bin")
    }

    lint {
        // a system-user helper on one known device: sharedUserId is the point of it
        disable += setOf("MissingApplicationIcon", "OldTargetApi", "GradleDependency", "AndroidGradlePluginVersion",
            "ExportedContentProvider")
        warningsAsErrors = true
    }
}
