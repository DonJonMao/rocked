import java.util.Properties
import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Only an explicit -PfieldConfig=... on this invocation may embed field settings.
// Keep the SDK locator in local.properties separate from deployment secrets.
val fieldConfig = gradle.startParameter.projectProperties["fieldConfig"]?.takeIf(String::isNotBlank)
val localSecrets = Properties().apply {
    fieldConfig?.let { rootProject.file(it).inputStream().use { input -> load(input) } }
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

val directUrl = localSecrets.getProperty("inspection.directUrl", "").trim()
if (directUrl.isNotBlank()) {
    val uri = URI(directUrl)
    require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
        uri.rawQuery == null && uri.rawFragment == null && uri.rawPath == "/api/inspection" &&
        uri.port in -1..65535 && uri.port != 0) { "Invalid inspection.directUrl" }
}
val employeeCompanion = directUrl.isBlank() && when (localSecrets.getProperty("inspection.employeeRelay", "false").trim()) {
    "true" -> true
    "false" -> false
    else -> error("inspection.employeeRelay must be true or false")
}
val glassApplicationId = localSecrets.getProperty("android.glassApplicationId", "com.inspection.demo.glass")
    .trim()
    .ifBlank { "com.inspection.demo.glass" }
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
    namespace = "com.inspection.demo.glass"
    compileSdk = 34
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all { test ->
            test.maxHeapSize = "1536m"
            // Robolectric emulates ParcelFileDescriptor in the MediaStore test on JDK 17.
            test.jvmArgs("--add-opens=java.base/java.io=ALL-UNNAMED")
            System.getenv("ROBOLECTRIC_JARS")?.let { test.systemProperty("robolectric.dependency.dir", it) }
        }
    }

    defaultConfig {
        applicationId = glassApplicationId
        minSdk = 29
        targetSdk = 34
        versionCode = 7
        versionName = "0.2.1"
        buildConfigField("String", "DIRECT_URL", buildConfigString("inspection.directUrl"))
        buildConfigField("boolean", "EMPLOYEE_COMPANION", "Boolean.parseBoolean(\"$employeeCompanion\")")
        resValue("string", "inspection_glass_label", when {
            directUrl.isNotBlank() && URI(directUrl).host == "127.0.0.1" -> "员工巡检 USB"
            directUrl.isNotBlank() -> "员工巡检 Wi-Fi"
            employeeCompanion -> "员工巡检中转"
            else -> "巡检眼镜端"
        })
        buildConfigField("String", "ROKID_CLIENT_ID", buildConfigString("rokid.clientId"))
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions { jvmTarget = "1.8" }
    buildFeatures { buildConfig = true }
    if (gradle.startParameter.projectProperties["managedUiTests"] == "true") {
        sourceSets.getByName("test") { java.srcDirs("../managed-test", "src/managedTest/java") }
        testOptions.unitTests.all { it.outputs.upToDateWhen { false } }
    }
    if (gradle.startParameter.projectProperties["glassCommissioningCa"] == "true") {
        require(directUrl.isNotEmpty() && file("src/commissioning/res/raw/inspection_ca.crt").isFile) {
            "The private direct Debug build requires inspection.directUrl and inspection_ca.crt"
        }
        sourceSets.getByName("debug") { res.srcDir("src/commissioning/res") }
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        jniLibs.pickFirsts += "lib/arm64-v8a/libr2aud.so"
        jniLibs.pickFirsts += "lib/armeabi-v7a/libr2aud.so"
    }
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
    testImplementation("junit:junit:4.13.2")
    implementation(project(":protocol"))
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("com.rokid.security:glass3.open.sdk:2.2.2-E") { exclude(group = "org.slf4j") }
    implementation("com.google.code.gson:gson:2.10.1")
}
