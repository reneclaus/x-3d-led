import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// The version is kept in android/version.properties, which scripts/release.sh updates; the script
// builds a release with -Px3dled.versionName/-Px3dled.versionCode before writing the new values.
val versionProps = Properties().apply { rootProject.file("version.properties").inputStream().use { load(it) } }
val appVersionName: String =
    providers.gradleProperty("x3dled.versionName").orNull ?: versionProps.getProperty("versionName")
val appVersionCode: Int =
    (providers.gradleProperty("x3dled.versionCode").orNull ?: versionProps.getProperty("versionCode")).toInt()

// Release signing comes from the environment (scripts/release.sh sets it from the keystore it
// manages). Without X3DLED_KEYSTORE, assembleRelease builds an unsigned APK.
val releaseKeystore: String? = providers.environmentVariable("X3DLED_KEYSTORE").orNull

android {
    namespace = "com.reneclaus.x3dled.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.reneclaus.x3dled"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = providers.environmentVariable("X3DLED_KEYSTORE_PASSWORD").orNull
                keyAlias = providers.environmentVariable("X3DLED_KEY_ALIAS").orNull ?: "x3dled"
                keyPassword = providers.environmentVariable("X3DLED_KEY_PASSWORD").orNull ?: storePassword
            }
        }
    }

    buildTypes {
        debug {
            // Debug builds install beside a release build (different signing keys cannot update
            // each other); their name in the launcher is "x-3d-led debug" (src/debug/res).
            applicationIdSuffix = ".debug"
        }
        release {
            signingConfig = if (releaseKeystore != null) signingConfigs.getByName("release") else null
            isMinifyEnabled = false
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
        buildConfig = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation(project(":core"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.kotlinx.coroutines.android)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)

    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}
