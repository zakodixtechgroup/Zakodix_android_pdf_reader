import java.util.Properties

plugins {
    id("com.android.application")
}

// Single source of truth for the version: VERSION_NAME in ../version.properties (SemVer).
// Android versionCode is derived from it: major * 10000 + minor * 100 + patch.
val versionProps = Properties()
val versionPropsFile = rootProject.file("version.properties")
require(versionPropsFile.exists()) { "version.properties is missing" }
versionPropsFile.inputStream().use { versionProps.load(it) }
val appVersionName = versionProps.getProperty("VERSION_NAME")?.trim().orEmpty()
val versionMatch = Regex("""^(\d+)\.(\d+)\.(\d+)(?:[-+].*)?$""").matchEntire(appVersionName)
    ?: error("VERSION_NAME in version.properties must look like 1.0.0, got: '$appVersionName'")
val appVersionCode = versionMatch.groupValues[1].toInt() * 10_000 +
    versionMatch.groupValues[2].toInt() * 100 +
    versionMatch.groupValues[3].toInt()

val keystoreProperties = Properties()
val keystorePropertiesFile = rootProject.file("keystore.properties")
val hasReleaseKeystore = keystorePropertiesFile.exists()
if (hasReleaseKeystore) {
    keystorePropertiesFile.inputStream().use { keystoreProperties.load(it) }
}

android {
    namespace = "tech.zakodix.pdfreader"
    compileSdk = 37

    defaultConfig {
        applicationId = "tech.zakodix.pdfreader"
        minSdk = 26
        targetSdk = 37
        versionCode = appVersionCode
        versionName = appVersionName
    }

    signingConfigs {
        create("release") {
            if (hasReleaseKeystore) {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Signed with the release key when keystore.properties exists (local maintainer build);
            // clones without the keystore still get an installable debug-signed release build.
            signingConfig = if (hasReleaseKeystore) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
