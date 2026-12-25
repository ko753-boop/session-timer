import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
    }
}

fun signingProp(envKey: String, localKey: String = envKey): String {
    return (System.getenv(envKey) ?: localProps.getProperty(localKey) ?: "").trim()
}

val fixedKeystorePath = signingProp("SIGNING_KEYSTORE_PATH")
val fixedStorePassword = signingProp("SIGNING_STORE_PASSWORD")
val fixedKeyAlias = signingProp("SIGNING_KEY_ALIAS")
val fixedKeyPassword = signingProp("SIGNING_KEY_PASSWORD").ifEmpty { fixedStorePassword }

val hasFixedSigning = fixedKeystorePath.isNotEmpty() &&
    fixedStorePassword.isNotEmpty() &&
    fixedKeyAlias.isNotEmpty() &&
    file(fixedKeystorePath).exists()

val ciRunNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
val computedVersionCode = System.getenv("APP_VERSION_CODE")?.toIntOrNull()
    ?: ciRunNumber?.let { 100 + it }
    ?: 1
val computedVersionName = System.getenv("APP_VERSION_NAME")?.takeIf { it.isNotBlank() }
    ?: "1.0.${ciRunNumber ?: 0}"

android {
    namespace = "com.personal.sessiontimer"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.personal.sessiontimer"
        minSdk = 29
        targetSdk = 35
        versionCode = computedVersionCode
        versionName = computedVersionName
    }

    signingConfigs {
        if (hasFixedSigning) {
            getByName("debug") {
                storeFile = file(fixedKeystorePath)
                storePassword = fixedStorePassword
                keyAlias = fixedKeyAlias
                keyPassword = fixedKeyPassword
            }
            create("fixedRelease") {
                storeFile = file(fixedKeystorePath)
                storePassword = fixedStorePassword
                keyAlias = fixedKeyAlias
                keyPassword = fixedKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            if (hasFixedSigning) {
                signingConfig = signingConfigs.getByName("debug")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (hasFixedSigning) {
                signingConfig = signingConfigs.getByName("fixedRelease")
            }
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
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.core)

    testImplementation(libs.junit)
    debugImplementation(libs.androidx.ui.tooling)
}
