plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// One permanent key means Android can update the app in place and keep designs and settings.
// CI supplies it from GitHub secrets. Without it, a build gets a separate "temporary"
// identity, so a throwaway key can never occupy the permanent app's slot on a phone.
val keyFile = System.getenv("GLUFORM_KEYSTORE")?.takeIf { it.isNotBlank() }?.let { file(it) }
val permanent = keyFile != null
if (permanent) require(keyFile!!.isFile) { "GLUFORM_KEYSTORE does not point to a file." }
// Minutes since 1970 always rise, on every branch and workflow.
val buildCode = System.getenv("GLUFORM_VERSION_CODE")?.takeIf { it.isNotBlank() }?.toInt() ?: 1
val buildLabel = System.getenv("GLUFORM_BUILD")?.takeIf { it.isNotBlank() } ?: "local"

android {
    if (permanent) signingConfigs.create("permanent") {
        storeFile = keyFile
        storeType = "pkcs12"
        storePassword = System.getenv("GLUFORM_KEYSTORE_PASSWORD")
        keyAlias = System.getenv("GLUFORM_KEY_ALIAS")
        keyPassword = System.getenv("GLUFORM_KEYSTORE_PASSWORD")
    }
    namespace = "com.gluform.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.gluform.app"
        minSdk = 26
        targetSdk = 35
        versionCode = buildCode
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    buildTypes {
        debug {
            // Install beside normal GLUform so device tests cannot remove existing designs.
            applicationIdSuffix = if (permanent) ".dev" else ".dev.temporary"
            versionNameSuffix = "-dev.$buildLabel"
            manifestPlaceholders["appLabel"] = if (permanent) "GLUform Dev" else "GLUform Temporary"
            if (permanent) signingConfig = signingConfigs.getByName("permanent")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    packaging { jniLibs { useLegacyPackaging = true } }
}

dependencies {
    val bom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(bom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    androidTestImplementation(bom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
