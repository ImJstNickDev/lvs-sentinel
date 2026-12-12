
plugins {
    id("com.android.application")
}

// Release signing with the project key, kept outside the repository. Configure it in
// ~/.gradle/gradle.properties or the environment:
//   LVS_KEYSTORE=/path/to/sentinel-release.p12   LVS_KEY_ALIAS=sentinel
//   LVS_KEYSTORE_PASS_FILE=/path/to/sentinel-release.pass
// Without it the release APK is built unsigned (as in CI).
fun setting(name: String): String? =
    providers.gradleProperty(name).orNull ?: providers.environmentVariable(name).orNull

android {
    namespace = "org.lvs.sentinel"
    compileSdk = 36

    defaultConfig {
        applicationId = "org.lvs.sentinel"
        minSdk = 34
        targetSdk = 34
        versionCode = 110
        versionName = "0.11.0"
    }

    buildFeatures {
        buildConfig = true
    }

    val keystore = setting("LVS_KEYSTORE")
    signingConfigs {
        if (keystore != null) {
            create("lvs") {
                storeFile = file(keystore)
                storeType = "PKCS12"
                val pass = setting("LVS_KEYSTORE_PASS_FILE")?.let { file(it).readText().trim() } ?: setting("LVS_KEYSTORE_PASS")
                storePassword = pass
                keyPassword = pass
                keyAlias = setting("LVS_KEY_ALIAS") ?: "sentinel"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (keystore != null) signingConfig = signingConfigs.getByName("lvs")
        }
    }

    packaging {
        resources.excludes += setOf("META-INF/**", "kotlin/**", "DebugProbesKt.bin")
    }

    lint {
        // Sentinel is a privileged system app on one known device; these checks target store apps.
        disable += setOf("ProtectedPermissions", "MissingApplicationIcon", "SetTextI18n", "HardcodedText",
            // The state is written synchronously on purpose: the request counter must be on disk before a request leaves.
            "ApplySharedPref",
            // The one supported device runs Android 14 (API 34).
            "OldTargetApi", "GradleDependency",
            // "a newer Gradle/AGP is out": depends on the day, not on the code; updates are done on purpose
            "AndroidGradlePluginVersion")
        warningsAsErrors = true
    }
}

dependencies {
    implementation("com.google.zxing:core:3.5.4")
    testImplementation("junit:junit:4.13.2")
}
