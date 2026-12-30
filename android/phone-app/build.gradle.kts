import java.net.URI
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.kapt")
}

// Only an explicit -PfieldConfig=... on this invocation may embed field settings.
// Keep the SDK locator in local.properties separate from deployment secrets.
val fieldConfig = gradle.startParameter.projectProperties["fieldConfig"]?.takeIf(String::isNotBlank)
val localSecrets = Properties().apply {
    fieldConfig?.let { rootProject.file(it).inputStream().use { input -> load(input) } }
}
localSecrets.getProperty("inspection.syncUrl")?.takeIf(String::isNotBlank)?.let { endpoint ->
    val uri = runCatching { URI(endpoint) }.getOrNull()
    require(uri != null && uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null &&
        uri.query == null && uri.fragment == null && uri.path.endsWith("/reports")) {
        "inspection.syncUrl must be HTTPS without credentials, query or fragment and end in /reports"
    }
}

val employeeRelay = when (localSecrets.getProperty("inspection.employeeRelay", "false").trim()) {
    "true" -> true
    "false" -> false
    else -> error("inspection.employeeRelay must be true or false")
}
if (employeeRelay) {
    val uri = URI(localSecrets.getProperty("inspection.syncUrl", ""))
    require(uri.rawPath == "/api/inspection/reports" && uri.port in -1..65535 && uri.port != 0) {
        "The employee relay requires an HTTPS inspection.syncUrl ending in /api/inspection/reports"
    }
}

fun buildConfigString(key: String): String {
    val value = localSecrets.getProperty(key, "")
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\r", "\\r")
        .replace("\n", "\\n")
    // Keep deployment values out of Kotlin's inlined Java constants when
    // switching between a private APK and an ordinary build in this checkout.
    return "String.valueOf(\"$value\")"
}

val phoneApplicationId = localSecrets.getProperty("android.phoneApplicationId", "com.inspection.demo.phone")
    .trim()
    .ifBlank { "com.inspection.demo.phone" }

val signingPropertyKeys = listOf(
    "android.signing.storeFile",
    "android.signing.storePassword",
    "android.signing.keyAlias",
    "android.signing.keyPassword",
)
val signingValues = signingPropertyKeys.map { localSecrets.getProperty(it, "").trim() }
val signingConfigured = signingValues.any(String::isNotBlank)
if (signingConfigured && signingValues.any(String::isBlank)) {
    error("android.signing.* must provide storeFile, storePassword, keyAlias and keyPassword together")
}

android {
    namespace = "com.inspection.demo.phone"
    compileSdk = 34
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all { test ->
            test.maxHeapSize = "1536m"
            System.getenv("ROBOLECTRIC_JARS")?.let { test.systemProperty("robolectric.dependency.dir", it) }
            System.getenv("SQLITE4JAVA_DIR")?.let { test.systemProperty("robolectric.sqliteMode", "LEGACY") }
        }
    }

    defaultConfig {
        applicationId = phoneApplicationId
        minSdk = 24
        targetSdk = 34
        versionCode = 7
        versionName = "0.2.1"
        buildConfigField("String", "ROKID_APP_ID", buildConfigString("rokid.appId"))
        buildConfigField("String", "ROKID_APP_SECRET", buildConfigString("rokid.appSecret"))
        buildConfigField("String", "ROKID_CLIENT_ID", buildConfigString("rokid.clientId"))
        buildConfigField("String", "REPORT_SYNC_URL", buildConfigString("inspection.syncUrl"))
        buildConfigField("boolean", "EMPLOYEE_RELAY", "Boolean.parseBoolean(\"$employeeRelay\")")
        // Server bearer credentials do not belong in an APK, including Debug.
        val paired = listOf("rokid.appId", "rokid.appSecret").all { key ->
            val value = localSecrets.getProperty(key, "").trim()
            value.isNotBlank() && !value.startsWith("replace-with-") && !value.startsWith("企业提供")
        }
        resValue("string", "inspection_pairing", if (paired) "PAIRING_CONFIGURED" else "PAIRING_UNCONFIGURED")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    // Room's kapt processor in the current AGP line still runs its stub
    // compiler with Kotlin 1.9 language semantics. Keep the source language
    // explicit while using the Kotlin 2.0.21 toolchain so clean lint runs do
    // not fall back implicitly.
    kotlinOptions {
        languageVersion = "1.9"
        jvmTarget = "1.8"
    }
    buildFeatures { buildConfig = true }
    if (gradle.startParameter.projectProperties["managedUiTests"] == "true") {
        sourceSets.getByName("test") { java.srcDirs("../managed-test", "src/managedTest/java") }
        testOptions.unitTests.all { it.outputs.upToDateWhen { false } }
    }
    // Opt into the locally generated CA only for a commissioning Debug APK.
    // A clean checkout without bootstrap.py still builds against system CAs.
    if (fieldConfig != null && gradle.startParameter.projectProperties["commissioningCa"] == "true") {
        require(file("src/commissioning/res/raw/inspection_ca.crt").isFile) { "Commissioning CA missing" }
        sourceSets.getByName("debug") {
            res.srcDir("src/commissioning/res")
        }
    }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    signingConfigs {
        if (signingConfigured) {
            create("enterpriseRelease") {
                storeFile = rootProject.file(signingValues[0])
                storePassword = signingValues[1]
                keyAlias = signingValues[2]
                keyPassword = signingValues[3]
            }
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            if (signingConfigured) signingConfig = signingConfigs.getByName("enterpriseRelease")
        }
    }
}

dependencies {
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.work:work-testing:2.9.1")
    implementation(project(":protocol"))
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("androidx.room:room-runtime:2.8.2")
    implementation("androidx.room:room-ktx:2.8.2")
    kapt("androidx.room:room-compiler:2.8.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.rokid.security:phone.sdk:2.2.2-E") { exclude(group = "org.slf4j") }
    implementation("com.google.code.gson:gson:2.10.1")
    testImplementation("junit:junit:4.13.2")
}
