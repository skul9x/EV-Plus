import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.gms.google-services")
}

val localProps = Properties().apply {
    val localPropsFile = rootProject.file("local.properties")
    if (localPropsFile.exists()) {
        localPropsFile.inputStream().use { load(it) }
    }
}

fun resolveConfigProperty(gradleKey: String, envKey: String? = null, localKey: String = gradleKey): String? {
    return (project.findProperty(gradleKey) as? String)?.takeIf { it.isNotBlank() }
        ?: envKey?.let { System.getenv(it)?.takeIf { v -> v.isNotBlank() } }
        ?: localProps.getProperty(localKey)?.takeIf { it.isNotBlank() }
}

fun resolveBuildSecret(key: String): String =
    resolveConfigProperty(gradleKey = key, envKey = key, localKey = key)?.trim() ?: ""

fun escapeBuildConfigString(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"")

android {
    namespace = "com.evcs.favorites"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.evplus.app"
        minSdk = 26
        targetSdk = 34
        val resolvedVersionCode = (project.findProperty("appVersionCode") as? String)?.toIntOrNull()
            ?: System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
            ?: 1
        val resolvedVersionName = (project.findProperty("appVersionName") as? String)?.takeIf { it.isNotBlank() }
            ?: "1.0.0"

        versionCode = resolvedVersionCode
        versionName = resolvedVersionName

        buildConfigField("String", "EVCS_HMAC_SECRET", "\"${escapeBuildConfigString(resolveBuildSecret("EVCS_HMAC_SECRET"))}\"")
        buildConfigField("String", "HERE_EXTRACTED_API_KEY", "\"${escapeBuildConfigString(resolveBuildSecret("HERE_EXTRACTED_API_KEY"))}\"")
        buildConfigField("String", "EVCS_SEARCH_TOKEN", "\"${escapeBuildConfigString(resolveBuildSecret("EVCS_SEARCH_TOKEN"))}\"")
        buildConfigField("String", "HERE_OAUTH_KEY_ID", "\"${escapeBuildConfigString(resolveBuildSecret("HERE_OAUTH_KEY_ID"))}\"")
        buildConfigField("String", "HERE_OAUTH_KEY_SECRET", "\"${escapeBuildConfigString(resolveBuildSecret("HERE_OAUTH_KEY_SECRET"))}\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    signingConfigs {
        create("release") {
            val storeFilePath = resolveConfigProperty(
                gradleKey = "android.injected.signing.store.file",
                envKey = "SIGNING_STORE_FILE",
                localKey = "SIGNING_STORE_FILE"
            )
            if (!storeFilePath.isNullOrBlank()) {
                storeFile = file(storeFilePath)
                storePassword = resolveConfigProperty(
                    gradleKey = "android.injected.signing.store.password",
                    envKey = "SIGNING_STORE_PASSWORD",
                    localKey = "SIGNING_STORE_PASSWORD"
                )
                keyAlias = resolveConfigProperty(
                    gradleKey = "android.injected.signing.key.alias",
                    envKey = "SIGNING_KEY_ALIAS",
                    localKey = "SIGNING_KEY_ALIAS"
                )
                keyPassword = resolveConfigProperty(
                    gradleKey = "android.injected.signing.key.password",
                    envKey = "SIGNING_KEY_PASSWORD",
                    localKey = "SIGNING_KEY_PASSWORD"
                )
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            val releaseSigning = signingConfigs.getByName("release")
            if (releaseSigning.storeFile != null) {
                signingConfig = releaseSigning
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
        freeCompilerArgs += listOf("-Xskip-metadata-version-check")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.11"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.7.0")
    implementation("androidx.activity:activity-compose:1.8.2")

    val composeBom = platform("androidx.compose:compose-bom:2024.04.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.profileinstaller:profileinstaller:1.3.1")

    // Storage & Security
    implementation("androidx.datastore:datastore-preferences:1.0.0")

    // Image Loading
    implementation("io.coil-kt:coil-compose:2.6.0")

    // Location
    implementation("com.google.android.gms:play-services-location:21.2.0")

    // Network & Serialization
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.0")

    // Firebase
    implementation(platform("com.google.firebase:firebase-bom:33.10.0"))
    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.firebase:firebase-firestore")
    implementation("com.google.firebase:firebase-appcheck-playintegrity")
    debugImplementation("com.google.firebase:firebase-appcheck-debug")

    // AndroidX Credentials & Google ID
    implementation("androidx.credentials:credentials:1.3.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.3.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")

    // Android Auto Car App Library
    implementation("androidx.car.app:app:1.7.0")
    implementation("androidx.car.app:app-projected:1.7.0")

    // Testing
    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.car.app:app-testing:1.7.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.0")
}

tasks.matching {
    it.name in setOf("assembleRelease", "bundleRelease", "packageRelease", "signReleaseBundle")
}.configureEach {
    doFirst {
        val injectedStore = project.findProperty("android.injected.signing.store.file") as? String
        val injectedStorePass = project.findProperty("android.injected.signing.store.password") as? String
        val injectedAlias = project.findProperty("android.injected.signing.key.alias") as? String
        val injectedKeyPass = project.findProperty("android.injected.signing.key.password") as? String
        val hasInjected = !injectedStore.isNullOrBlank() &&
            file(injectedStore).exists() &&
            !injectedStorePass.isNullOrBlank() &&
            !injectedAlias.isNullOrBlank() &&
            !injectedKeyPass.isNullOrBlank()

        val releaseSigning = android.signingConfigs.findByName("release")
        val hasReleaseConfig = releaseSigning?.storeFile?.exists() == true &&
            !releaseSigning.storePassword.isNullOrBlank() &&
            !releaseSigning.keyAlias.isNullOrBlank() &&
            !releaseSigning.keyPassword.isNullOrBlank()

        if (!hasInjected && !hasReleaseConfig) {
            throw GradleException(
                "Release signing credentials are missing. Provide -Pandroid.injected.signing.* or SIGNING_STORE_FILE/SIGNING_STORE_PASSWORD/SIGNING_KEY_ALIAS/SIGNING_KEY_PASSWORD."
            )
        }
    }
}
