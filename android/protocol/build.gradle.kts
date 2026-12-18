plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.inspection.demo.protocol"
    compileSdk = 34

    defaultConfig { minSdk = 24 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions { jvmTarget = "1.8" }
}

dependencies {
    implementation("com.google.code.gson:gson:2.10.1")
    testImplementation("junit:junit:4.13.2")
}

// Both APKs consume the same library asset. A field mapping must be an explicit
// command-line argument and is never picked up from a developer's gradle.properties.
val seedCatalog = rootProject.file("../seed/building4-catalog.json")
val catalogScript = rootProject.file("build-catalog.py")
val siteMapping = gradle.startParameter.projectProperties["siteCatalog"]?.let {
    require(File(it).isAbsolute) { "siteCatalog must be an absolute path" }
    File(it)
}
val catalogDirectory = layout.buildDirectory.dir("generated/inspectionAssets")
val generateInspectionCatalog by tasks.registering {
    inputs.file(seedCatalog)
    inputs.property("isSiteBuild", siteMapping != null)
    if (siteMapping != null) {
        inputs.file(siteMapping)
        inputs.file(catalogScript)
    }
    outputs.file(catalogDirectory.map { it.file("building4-catalog.json") })
    doLast {
        val destination = catalogDirectory.get().file("building4-catalog.json").asFile
        destination.parentFile.mkdirs()
        if (siteMapping == null) {
            seedCatalog.copyTo(destination, overwrite = true)
        } else {
            project.exec {
                commandLine("python3", catalogScript, "--mapping", siteMapping, "--output", destination)
            }
        }
    }
}
android.sourceSets.getByName("main").assets.srcDir(catalogDirectory)
tasks.named("preBuild").configure { dependsOn(generateInspectionCatalog) }
tasks.withType<Test>().configureEach {
    inputs.file(seedCatalog)
    inputs.files(rootProject.file("../protocol").listFiles().orEmpty().filter { it.isFile })
}

// Exercise the exact asset packaged by the library, not a maintained test copy.
listOf("Debug", "Release").forEach { variant ->
    tasks.withType<Test>().matching { it.name == "test${variant}UnitTest" }.configureEach {
        val assets = tasks.named("package${variant}Assets")
        val catalog = assets.map { task -> task.outputs.files.asFileTree.matching { include("**/building4-catalog.json") }.singleFile }
        dependsOn(assets)
        inputs.file(catalog)
        doFirst {
            systemProperty("inspection.catalog", catalog.get().absolutePath)
            systemProperty("inspection.site", siteMapping != null)
        }
    }
}
