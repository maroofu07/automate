import java.util.Properties
import org.gradle.api.GradleException

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}

fun signingProp(envKey: String, propKey: String): String? =
    System.getenv(envKey)?.takeIf { it.isNotBlank() }
        ?: keystoreProps.getProperty(propKey)?.takeIf { it.isNotBlank() }

val releaseKeystorePath = signingProp("RELEASE_KEYSTORE_PATH", "storeFile")
val releaseStorePassword = signingProp("RELEASE_KEYSTORE_PASSWORD", "storePassword")
val releaseKeyAlias = signingProp("RELEASE_KEY_ALIAS", "keyAlias")
val releaseKeyPassword = signingProp("RELEASE_KEY_PASSWORD", "keyPassword")

val resolvedReleaseKeystoreFile = releaseKeystorePath?.let { path ->
    val candidate = file(path)
    if (candidate.isAbsolute) candidate else rootProject.file(path)
}

val hasValidReleaseSigning =
    resolvedReleaseKeystoreFile != null &&
    resolvedReleaseKeystoreFile.exists() &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

android {
    namespace = "app.locationreply.mobile"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.locationreply.mobile"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (hasValidReleaseSigning) {
            create("release") {
                storeFile = resolvedReleaseKeystoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isDebuggable = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Release builds NEVER fall back to debug signing or hardcoded passwords.
            // Configure one persistent keystore via GitHub Secrets or local gitignored keystore.properties.
            signingConfig = if (hasValidReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                null
            }
        }
        debug {
            applicationIdSuffix = ".debug"
            isDebuggable = true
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
    }
}

gradle.taskGraph.whenReady {
    val wantsReleaseBuild = allTasks.any { task ->
        task.project == project &&
            task.name.contains("Release") &&
            (task.name.startsWith("assemble") ||
                task.name.startsWith("bundle") ||
                task.name.startsWith("package") ||
                task.name.startsWith("sign"))
    }
    if (wantsReleaseBuild && !hasValidReleaseSigning) {
        val missing = buildList {
            if (releaseKeystorePath.isNullOrBlank()) {
                add("RELEASE_KEYSTORE_PATH (or storeFile in keystore.properties)")
            } else if (resolvedReleaseKeystoreFile == null || !resolvedReleaseKeystoreFile.exists()) {
                add("Keystore file not found at '$releaseKeystorePath'")
            }
            if (releaseStorePassword.isNullOrBlank()) add("RELEASE_KEYSTORE_PASSWORD (or storePassword)")
            if (releaseKeyAlias.isNullOrBlank()) add("RELEASE_KEY_ALIAS (or keyAlias)")
            if (releaseKeyPassword.isNullOrBlank()) add("RELEASE_KEY_PASSWORD (or keyPassword)")
        }
        throw GradleException(
            "Release APK signing is not configured! Missing: ${missing.joinToString(", ")}. " +
            "Set GitHub Secrets (RELEASE_KEYSTORE_BASE64, RELEASE_KEYSTORE_PASSWORD, RELEASE_KEY_ALIAS, RELEASE_KEY_PASSWORD) " +
            "or create a local gitignored keystore.properties using one persistent release keystore. " +
            "See README.md for instructions. (Debug builds remain independent via ./gradlew assembleDebug)"
        )
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation(platform("androidx.compose:compose-bom:2024.11.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // Google Play Services Location for FusedLocationProviderClient
    implementation("com.google.android.gms:play-services-location:21.3.0")
}
