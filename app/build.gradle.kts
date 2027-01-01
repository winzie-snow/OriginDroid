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
        manifestPlaceholders["appLabel"] = "OriginDroid"
        minSdk = 31
        targetSdk = 35
        versionCode = 32
        versionName = "0.32-native"
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild { cmake { arguments += "-DANDROID_STL=c++_static" } }
    }
    // Temporary independent test install. CI uses disposable debug keys.
    buildTypes.getByName("debug") {
        applicationIdSuffix = ".test32"
        manifestPlaceholders["appLabel"] = "OriginDroid Test 0.32"
    }
    // The optional download build cannot launch guests or package their tools.
    buildTypes.create("repair") {
        applicationIdSuffix = ".test12"
        manifestPlaceholders["appLabel"] = "OriginDroid Test 0.12"
        signingConfig = signingConfigs.getByName("debug")
        externalNativeBuild { cmake { targets += "ota_zstd" } }
        matchingFallbacks += "release"
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }
    packaging { jniLibs { useLegacyPackaging = true } }
    buildFeatures { compose = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}

androidComponents.onVariants { variant ->
    if (variant.buildType == "repair") {
        variant.outputs.forEach {
            it.versionCode.set(12)
            it.versionName.set("0.12-repair")
        }
    } else {
        variant.sources.jniLibs?.addStaticSourceDirectory("build/engine/lib")
        if (variant.buildType == "debug")
            variant.sources.assets?.addStaticSourceDirectory("build/probe-assets")
    }
    variant.sources.assets?.addStaticSourceDirectory("build/engine/assets")
}

val ndkDir = androidComponents.sdkComponents.ndkDirectory
val helperDir = layout.buildDirectory.dir("runtime-tools/arm64-v8a")
val buildEngineTools = tasks.register<Exec>("buildEngineTools") {
    workingDir(rootProject.projectDir)
    doFirst { environment("ANDROID_NDK_HOME", ndkDir.get().asFile.absolutePath) }
    commandLine("python3", "scripts/native_tools.py", engine, helperDir.get().asFile)
    inputs.dir(engine.resolve("tawcroot"))
    inputs.dir(engine.resolve("scripts/lib"))
    inputs.files(engine.resolve("deps/deps.list"), file("src/main/cpp/origin_fd.h"),
        file("src/main/cpp/origin_registry.h"),
        file("src/main/cpp/origin_trace.c"), file("src/main/cpp/origin_trace.h"),
        rootProject.file("scripts/native_tools.py"), rootProject.file("scripts/guest-fd.patch"))
    outputs.dir(helperDir)
}
val stageEngine = tasks.register<Sync>("stageEngine") {
    dependsOn(buildEngineTools)
    into(layout.buildDirectory.dir("engine"))
    from(helperDir) {
        include("libtawcroot.so", "libbinderd.so")
        into("lib/arm64-v8a")
    }
    from(rootProject.files("LICENSE", "NOTICE.md", "notices")) {
        into("assets/licenses")
    }
}
val sdkDir = androidComponents.sdkComponents.sdkDirectory
val probeAssets = layout.buildDirectory.dir("probe-assets")
val buildArtProbe = tasks.register<Exec>("buildArtProbe") {
    workingDir(rootProject.projectDir)
    inputs.files(rootProject.file("guest-probe/OriginProbe.java"), rootProject.file("guest-probe/OriginFramework.java"),
        rootProject.file("guest-probe/binder_probe.c"), rootProject.file("guest-probe/zygote_probe.c"),
        rootProject.file("scripts/build-art-probe.sh"))
    outputs.file(probeAssets.map { it.file("origin-probe.dex") })
    outputs.file(probeAssets.map { it.file("origin-binder") })
    outputs.file(probeAssets.map { it.file("origin-zygote") })
    doFirst {
        commandLine("bash", "scripts/build-art-probe.sh", sdkDir.get().asFile.absolutePath,
            probeAssets.get().asFile.absolutePath, ndkDir.get().asFile.absolutePath)
    }
}
tasks.named("preBuild") { dependsOn(stageEngine, buildArtProbe) }

// JVM tests use the same pinned decoder and JNI entry point as the phone.
val decoderDir = layout.buildDirectory.dir("host-decoder")
val buildTestDecoder = tasks.register<Exec>("buildTestDecoder") {
    workingDir(rootProject.projectDir)
    commandLine("bash", "scripts/test-decoder.sh", decoderDir.get().asFile.absolutePath)
    inputs.files(file("src/main/cpp/ota_zstd.c"), file("src/main/cpp/ota_stream.h"),
        rootProject.file("scripts/test-decoder.sh"),
        rootProject.file("third_party/zstd/lib"))
    inputs.files(file("src/main/cpp/erofs"), rootProject.file("third_party/erofs/include"),
        rootProject.file("third_party/erofs/lib"), rootProject.file("third_party/lz4/lib"))
    outputs.file(decoderDir.map { it.file("libota_zstd.so") })
    outputs.file(decoderDir.map { it.file("liborigin_erofs.so") })
}
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    dependsOn(buildTestDecoder)
    inputs.files(buildTestDecoder)
    systemProperty("java.library.path", decoderDir.get().asFile.absolutePath)
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.9.4")
    implementation("androidx.core:core-ktx:1.17.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
