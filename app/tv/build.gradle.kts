import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose.compiler)
    alias(libs.plugins.kotlin.parcelize)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

java { toolchain { languageVersion = Versions.JAVA } }

android {
    namespace = "dev.jdtech.jellyfin"
    compileSdk = Versions.COMPILE_SDK
    buildToolsVersion = Versions.BUILD_TOOLS

    defaultConfig {
        applicationId = "tv.jellyx.app.tv"
        minSdk = Versions.MIN_SDK
        targetSdk = Versions.TARGET_SDK

        versionCode = Versions.APP_CODE
        versionName = Versions.APP_NAME
        resValue("string", "search_suggest_authority", "tv.jellyx.app.tv.search")
        resValue("string", "tv_app_package_id", "tv.jellyx.app.tv")

        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    buildTypes {
        val localProperties =
            Properties().apply {
                val propsFile = rootProject.file("local.properties")
                if (propsFile.exists()) {
                    propsFile.inputStream().use { load(it) }
                }
            }
        val telemetryUrl =
            (localProperties
                    .getProperty("JELLYXTV_DEBUG_TELEMETRY_URL")
                    ?.trim()
                    ?.takeIf { it.isNotBlank() } ?: "https://telemetry.jellyxtv.duckdns.org")
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
        val telemetryKeyId =
            localProperties
                .getProperty("JELLYXTV_DEBUG_KEY_ID")
                ?.trim()
                .orEmpty()
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
        val telemetrySecret =
            localProperties
                .getProperty("JELLYXTV_DEBUG_SECRET")
                ?.trim()
                .orEmpty()
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
        if (telemetryKeyId.isBlank() || telemetrySecret.isBlank()) {
            logger.warn(
                "JELLYXTV_DEBUG_KEY_ID or JELLYXTV_DEBUG_SECRET is blank; debug telemetry will be inactive."
            )
        }

        named("debug") {
            if (
                providers
                    .gradleProperty("includeX86Abi")
                    .orNull
                    ?.equals("true", ignoreCase = true) == true
            ) {
                ndk { abiFilters += "x86_64" }
            }
            applicationIdSuffix = ".debug"
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            resValue("string", "search_suggest_authority", "tv.jellyx.app.tv.debug.search")
            resValue("string", "tv_app_package_id", "tv.jellyx.app.tv.debug")
            buildConfigField("boolean", "TELEMETRY_ENABLED", "true")
            buildConfigField("String", "TELEMETRY_URL", "\"$telemetryUrl\"")
            buildConfigField("String", "TELEMETRY_KEY_ID", "\"$telemetryKeyId\"")
            buildConfigField("String", "TELEMETRY_SECRET", "\"$telemetrySecret\"")
        }
        named("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            buildConfigField("boolean", "TELEMETRY_ENABLED", "false")
            buildConfigField("String", "TELEMETRY_URL", "\"\"")
            buildConfigField("String", "TELEMETRY_KEY_ID", "\"\"")
            buildConfigField("String", "TELEMETRY_SECRET", "\"\"")
        }
        register("staging") {
            initWith(getByName("release"))
            applicationIdSuffix = ".staging"
            resValue("string", "search_suggest_authority", "tv.jellyx.app.tv.staging.search")
            resValue("string", "tv_app_package_id", "tv.jellyx.app.tv.staging")
        }
    }

    flavorDimensions += "variant"
    productFlavors {
        register("libre") {
            dimension = "variant"
            isDefault = true
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
        resValues = true
    }

    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }

    dependenciesInfo {
        // Disables dependency metadata when building APKs.
        includeInApk = false
        // Disables dependency metadata when building Android App Bundles.
        includeInBundle = false
    }
}

androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        variant.packaging.dex.useLegacyPackaging.set(true)
    }
}

dependencies {
    implementation(projects.core)
    implementation(projects.data)
    implementation(projects.setup)
    implementation(projects.modes.film)
    implementation(projects.player.core)
    implementation(projects.player.local)
    implementation(projects.settings)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.core)
    implementation(libs.androidx.hilt.lifecycle.viewmodel.compose)
    implementation(libs.androidx.hilt.work)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.work)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.androidx.savedstate.compose)
    implementation(libs.androidx.paging.compose)
    implementation(libs.androidx.tv.material)
    implementation(libs.androidx.tvprovider)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.coil.network.cache.control)
    implementation(libs.coil.svg)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.jellyfin.core)
    ksp(libs.kotlin.metadata.jvm)
    implementation(libs.media3.ffmpeg.decoder)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.timber)

    debugImplementation(libs.androidx.compose.ui.tooling)
}
