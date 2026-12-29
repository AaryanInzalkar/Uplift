import groovy.json.JsonSlurper
import java.io.File
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

// Read optional public client configuration from untracked local.properties.
// Privileged secrets (service_role, FCM service account, signing keys) must NEVER be placed here.
val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) {
        file.inputStream().use(::load)
    }
}

fun localProp(name: String): String =
    localProperties.getProperty(name, "").trim().replace("\"", "\\\"")

android {
    namespace = "com.uplift.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.uplift.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0-alpha.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Local dev uses untracked local.properties (http://10.0.2.2:54321 + local anon key).
        buildConfigField("String", "SUPABASE_URL", "\"${localProp("SUPABASE_URL")}\"")
        buildConfigField(
            "String",
            "SUPABASE_PUBLISHABLE_KEY",
            "\"${localProp("SUPABASE_PUBLISHABLE_KEY")}\""
        )
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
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

    sourceSets {
        getByName("androidTest").assets.srcDir("$projectDir/schemas")
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

// Variant-complete Google Services plugin gate:
// Apply `com.google.gms.google-services` ONLY when every enabled build variant resolves a
// valid google-services.json matching that variant's exact applicationId. This prevents a
// debug-only config from breaking release builds and keeps unconfigured builds green.
fun hasValidGoogleServicesConfig(configFile: File, expectedPackageName: String): Boolean {
    return try {
        val root = JsonSlurper().parse(configFile) as? Map<*, *> ?: return false
        val projectInfo = root["project_info"] as? Map<*, *> ?: return false
        val projectId = projectInfo["project_id"] as? String ?: return false
        if (projectId.isBlank()) return false

        val clients = root["client"] as? List<*> ?: return false
        clients.any { entry ->
            val client = entry as? Map<*, *>
            val clientInfo = client?.get("client_info") as? Map<*, *>
            val mobileSdkAppId = clientInfo?.get("mobilesdk_app_id") as? String
            val androidInfo = clientInfo?.get("android_client_info") as? Map<*, *>
            val pkg = androidInfo?.get("package_name") as? String
            val apiKeys = client?.get("api_key") as? List<*>
            val hasValidApiKey = apiKeys?.any { keyEntry ->
                val keyMap = keyEntry as? Map<*, *>
                val currentKey = keyMap?.get("current_key") as? String
                currentKey != null && currentKey.isNotBlank()
            } == true
            mobileSdkAppId != null && mobileSdkAppId.isNotBlank() && pkg == expectedPackageName && hasValidApiKey
        }
    } catch (_: Exception) {
        false
    }
}

val baseAppId = android.defaultConfig.applicationId ?: "com.uplift.app"
val enabledVariantAppIds = android.buildTypes.map { bt ->
    val suffix = bt.applicationIdSuffix.orEmpty()
    bt.name to "$baseAppId$suffix"
}
val missingOrInvalidVariants = enabledVariantAppIds.filter { (variantName, expectedAppId) ->
    val variantConfig = file("src/$variantName/google-services.json")
    val resolvedConfig = when {
        variantConfig.isFile -> variantConfig
        file("google-services.json").isFile -> file("google-services.json")
        else -> null
    }
    resolvedConfig == null || !hasValidGoogleServicesConfig(resolvedConfig, expectedAppId)
}.map { (variantName, expectedAppId) -> "$variantName ($expectedAppId)" }

if (missingOrInvalidVariants.isEmpty()) {
    apply(plugin = "com.google.gms.google-services")
    logger.lifecycle("Google Services plugin applied for all enabled variants: ${enabledVariantAppIds.map { it.first }}")
} else {
    logger.lifecycle(
        "Google Services plugin skipped; missing or invalid google-services.json for variant(s): " +
            missingOrInvalidVariants.joinToString(", ")
    )
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.generateKotlin", "true")
}

dependencies {
    // Core AndroidX
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    // Jetpack Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    // Navigation
    implementation(libs.androidx.navigation.compose)

    // Hilt DI
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.androidx.hilt.navigation.compose)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)

    // Room
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // DataStore & WorkManager
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.work.runtime.ktx)

    // KotlinX
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    // Supabase SDK (Option A: 3.1.4) + Ktor 3.1.2 OkHttp
    implementation(platform(libs.supabase.bom))
    implementation(libs.supabase.auth)
    implementation(libs.supabase.postgrest)
    implementation(libs.supabase.functions)
    implementation(libs.supabase.storage)
    implementation(libs.supabase.realtime)
    implementation(libs.ktor.client.okhttp)

    // Coil 3
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)

    // Google Tink (Keystore-backed AEAD encryption for session & PKCE storage)
    implementation(libs.tink.android)

    // Firebase Cloud Messaging (Stage 6 Subphase 3.D.1 — firebase-bom 35.3.0 -> firebase-messaging 26.0.3)
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)

    // Unit testing
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockk)
    testImplementation(libs.turbine)

    // Instrumented testing
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.room.testing)

    // Debug tooling
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
