plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val engine = rootProject.file("third_party/wayondroid")

android {
    namespace = "dev.winzie.origindroid"
    compileSdk = 37
    ndkVersion = "28.2.13676358"
    defaultConfig {
        // Keep installations signed with the old preview key intact.
        applicationId = "dev.winzie.origindroid.runtime"
        minSdk = 31
        targetSdk = 35
        versionCode = 2
        versionName = "0.2-native"
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild { cmake { arguments += "-DANDROID_STL=c++_static" } }
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }
    packaging { jniLibs { useLegacyPackaging = true } }
    sourceSets.getByName("main") {
        jniLibs.srcDir(layout.buildDirectory.dir("engine/lib"))
        assets.srcDir(layout.buildDirectory.dir("engine/assets"))
    }
    buildFeatures { compose = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}

val ndkDir = androidComponents.sdkComponents.ndkDirectory
val buildEngineTools = tasks.register<Exec>("buildEngineTools") {
    workingDir(engine)
    doFirst { environment("ANDROID_NDK_HOME", ndkDir.get().asFile.absolutePath) }
    commandLine("bash", "tawcroot/build.sh", "--abi=aarch64")
    inputs.dir(engine.resolve("tawcroot"))
    outputs.files(listOf("libtawcroot.so", "libbinderd.so").map { engine.resolve("app/src/main/jniLibs/arm64-v8a/$it") })
}
val stageEngine = tasks.register<Sync>("stageEngine") {
    dependsOn(buildEngineTools)
    into(layout.buildDirectory.dir("engine"))
    from(engine.resolve("app/src/main/jniLibs/arm64-v8a")) {
        include("libtawcroot.so", "libbinderd.so")
        into("lib/arm64-v8a")
    }
    from(rootProject.file("LICENSE"), rootProject.file("NOTICE.md"), rootProject.file("notices")) {
        into("assets/licenses")
    }
}
tasks.named("preBuild") { dependsOn(stageEngine) }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.9.4")
    implementation("androidx.core:core-ktx:1.17.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
