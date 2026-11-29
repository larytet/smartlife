import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// Release signing comes from outside the repository: $TASKLANE_SIGNING, else ~/Android/tasklane-release.properties
// (storeFile, storePassword, keyAlias, keyPassword). Without it the release build is unsigned.
val signing = Properties().apply {
    val f = File(System.getenv("TASKLANE_SIGNING") ?: "${System.getProperty("user.home")}/Android/tasklane-release.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// Default Tuya cloud project keys, read from the [cloud] section of tuya.toml (gitignored) and compiled into the APK.
// They only set up new devices, and can be replaced in Settings. An APK built with them must NOT be published; without
// tuya.toml the fields are empty and the app asks for keys instead.
fun tomlSection(section: String): Map<String, String> {
    val f = rootProject.file("tuya.toml")
    val out = mutableMapOf<String, String>()
    if (f.exists() && !project.hasProperty("noCloudKeys")) {   // -PnoCloudKeys builds an APK without any keys
        var inSection = false
        f.forEachLine { raw ->
            val line = raw.trim()
            if (line.startsWith("[")) inSection = line == "[$section]"
            else if (inSection) Regex("""(\w+)\s*=\s*"([^"]*)"""").matchEntire(line)?.let { out[it.groupValues[1]] = it.groupValues[2] }
        }
    }
    return out
}
val tuyaCloud: Map<String, String> = tomlSection("cloud")
// Tuya App SDK keys ([android] section): meant to ship inside an app; they only create and sign in accounts of this app.
val tuyaApp: Map<String, String> = tomlSection("android")

android {
    namespace = "com.smartlife.relay"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.smartlife.relay"
        minSdk = 26
        targetSdk = 35
        versionCode = 4
        versionName = "0.4.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // OAuth "Web application" client ID of the Google Cloud project; empty hides Google sign-in.
        // Read from local.properties (gitignored): google.webClientId=...
        buildConfigField("String", "TUYA_APP_KEY", "\"${tuyaApp["app_key"] ?: ""}\"")
        buildConfigField("String", "TUYA_APP_SECRET", "\"${tuyaApp["app_secret"] ?: ""}\"")
        buildConfigField("String", "TUYA_CLOUD_ACCESS_ID", "\"${tuyaCloud["access_id"] ?: ""}\"")
        buildConfigField("String", "TUYA_CLOUD_ACCESS_SECRET", "\"${tuyaCloud["access_secret"] ?: ""}\"")
        buildConfigField("String", "TUYA_CLOUD_REGION", "\"${tuyaCloud["region"] ?: "eu"}\"")
        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", "\"${localProps.getProperty("google.webClientId", "")}\"")
    }

    signingConfigs {
        if (signing.containsKey("storeFile")) create("release") {
            storeFile = File(signing.getProperty("storeFile"))
            storePassword = signing.getProperty("storePassword")
            keyAlias = signing.getProperty("keyAlias")
            keyPassword = signing.getProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isReturnDefaultValues = true }   // android.util.Log is a no-op in JVM tests
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources {
            // The three BouncyCastle jars each ship this OSGi descriptor; it is not needed on Android.
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }
}

// The Tuya SDK lists an annotation processor that is not published; its docs say to exclude it.
configurations.all { exclude(group = "com.thingclips.smart", module = "thingsmart-modularCampAnno") }

dependencies {
    val bom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(bom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.navigation:navigation-compose:2.8.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.credentials:credentials:1.3.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.3.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")
    // TLS with a pre-shared key, in the server role: Android's own TLS stack does not expose PSK suites.
    implementation("org.bouncycastle:bctls-jdk18on:1.78.1")
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
    implementation("org.bouncycastle:bcutil-jdk18on:1.78.1")
    // QR codes for sharing devices: ZXing core draws them; Google's code scanner (no camera permission) reads them.
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")

    // Tuya App SDK (closed source, official). Needs the security package from the Tuya console in app/libs (gitignored).
    implementation("com.thingclips.smart:thingsmart:7.11.3")
    implementation("com.alibaba:fastjson:1.1.67.android")                  // required by the SDK
    implementation("com.squareup.okhttp3:okhttp-urlconnection:3.14.9")     // required by the SDK
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar"))))

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")

    androidTestImplementation(bom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
}
