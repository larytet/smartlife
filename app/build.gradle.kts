import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// Release signing comes from keystore.properties at the repository root (gitignored):
// storeFile, storePassword, keyAlias, keyPassword. Without it the release build is unsigned.
val signing = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// Cloud project keys for the "real" flavor, read from the [cloud] section of tuya.toml (gitignored). They are used to
// request pairing tokens and to list/switch devices, and are compiled into that flavor only: never publish a real build.
val tuyaCloud: Map<String, String> = run {
    val f = rootProject.file("tuya.toml")
    val out = mutableMapOf<String, String>()
    if (f.exists()) {
        var inCloud = false
        f.forEachLine { raw ->
            val line = raw.trim()
            if (line.startsWith("[")) inCloud = line == "[cloud]"
            else if (inCloud) Regex("""(\w+)\s*=\s*"([^"]*)"""").matchEntire(line)?.let { out[it.groupValues[1]] = it.groupValues[2] }
        }
    }
    out
}

android {
    namespace = "com.smartlife.relay"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.smartlife.relay"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // OAuth "Web application" client ID of the Google Cloud project; empty hides Google sign-in.
        // Read from local.properties (gitignored): google.webClientId=...
        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", "\"${localProps.getProperty("google.webClientId", "")}\"")
    }

    // "fake" runs entirely on the in-memory backend and contains no keys (this is the flavor that may be published).
    // "real" talks to the Tuya cloud with the project keys from tuya.toml and installs next to "fake".
    flavorDimensions += "backend"
    productFlavors {
        create("fake") {
            dimension = "backend"
            buildConfigField("String", "TUYA_CLOUD_ACCESS_ID", "\"\"")
            buildConfigField("String", "TUYA_CLOUD_ACCESS_SECRET", "\"\"")
            buildConfigField("String", "TUYA_CLOUD_REGION", "\"eu\"")
        }
        create("real") {
            dimension = "backend"
            applicationIdSuffix = ".real"
            versionNameSuffix = "-real"
            buildConfigField("String", "TUYA_CLOUD_ACCESS_ID", "\"${tuyaCloud["access_id"] ?: ""}\"")
            buildConfigField("String", "TUYA_CLOUD_ACCESS_SECRET", "\"${tuyaCloud["access_secret"] ?: ""}\"")
            buildConfigField("String", "TUYA_CLOUD_REGION", "\"${tuyaCloud["region"] ?: "eu"}\"")
        }
    }

    signingConfigs {
        if (signing.containsKey("storeFile")) create("release") {
            storeFile = rootProject.file(signing.getProperty("storeFile"))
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
