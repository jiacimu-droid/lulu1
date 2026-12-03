import java.util.Base64

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Only explicit, licensed local SDK builds include Native Cubism Core.
// Default CI/phone APKs remain independent of proprietary binary files.
val localCubismSdkPath = providers.gradleProperty("luluNativeSdkDir").orNull
val arcadeAssets = layout.buildDirectory.dir("generated/arcadeAssets")
val bundleArcade by tasks.registering(Sync::class) {
    into(arcadeAssets)
    from(rootProject.file("preview/arcade")) {
        include("index.html", "arcade.css", "arcade.js", "relic-map.js", "chest-show.js",
            "art/*.webp")
        into("arcade")
    }
    from(rootProject.file("preview/world-joystick.js"))
    from("src/main/res/drawable-nodpi") {
        include("game_relic_camp.webp")

        rename("game_relic_camp.webp", "relic.webp")
        into("arcade/art")
    }
}
val fixedDebugKeystore = layout.buildDirectory.file("signing/lulu-debug.keystore").get().asFile
val encodedDebugKeystore = rootProject.file("ci/lulu-debug.keystore.b64")
if (encodedDebugKeystore.exists() && !fixedDebugKeystore.exists()) {
    fixedDebugKeystore.parentFile.mkdirs()
    fixedDebugKeystore.writeBytes(
        Base64.getDecoder().decode(encodedDebugKeystore.readText().trim()),
    )
}

// Keep the uploaded launcher artwork as data in git, then decode it into a real PNG
// before Android resource processing. This avoids vector redraws changing the image.
val encodedLauncherIcon = project.file("src/main/icon/lulu_exact_icon.png.b64")
val generatedLauncherRes = layout.buildDirectory.dir("generated/luluLauncherRes").get().asFile
val generatedLauncherIcon = generatedLauncherRes.resolve("drawable/lulu_exact_icon.png")
if (encodedLauncherIcon.exists()) {
    generatedLauncherIcon.parentFile.mkdirs()
    generatedLauncherIcon.writeBytes(
        Base64.getDecoder().decode(encodedLauncherIcon.readText().trim()),
    )
}

android {
    namespace = "com.jiacimu.lulu"
    compileSdk = 35
    ndkVersion = "27.0.12077973"

    defaultConfig {
        // Keep this stable so every Lulu1 APK can cover-install the previous Lulu1 build.
        applicationId = "app.lulu"
        minSdk = 26
        targetSdk = 35
        // The supported Lulu phone is ARM64. Ship the JNI runtime with every installable variant.
        ndk { abiFilters += "arm64-v8a" }
        if (!localCubismSdkPath.isNullOrBlank()) {
            externalNativeBuild {
                cmake {
                    arguments += "-DLULU_CUBISM_NATIVE_SDK_DIR=${file(localCubismSdkPath).absolutePath}"
                }
            }
        }
        val releaseNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()?.coerceIn(1, 2_000_000_000) ?: 1
        val revision = System.getenv("GITHUB_SHA")?.takeIf { it.matches(Regex("[0-9a-fA-F]{40}")) }?.take(12) ?: "local"
        // Android installation order is strictly monotonic, independently of
        // the public marketing version. Existing 1.0.10xxx APKs must upgrade.
        versionCode = releaseNumber
        // One deliberately versioned public release can have many CI builds.
        // Keep versionName readable (1.1), never append the build/run counter.
        versionName = providers.gradleProperty("luluVersionName").get()
        buildConfigField("String", "BUILD_REVISION", "\"$revision\"")
    }

    sourceSets {
        getByName("main").res.srcDir(generatedLauncherRes)
        getByName("main").assets.srcDir(arcadeAssets)
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        getByName("debug") {
            if (fixedDebugKeystore.exists()) {
                storeFile = fixedDebugKeystore
                storePassword = "lulu-ci-debug"
                keyAlias = "lulu"
                keyPassword = "lulu-ci-debug"
            }
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("debug")
        }
        getByName("release") {
            // Android 16 ART rejected R8's rewritten large coroutine method
            // LuluDeviceToolBridge.respond (VerifyError, Undefined v307).
            // Treat all installable variants as D8-only until the public
            // decision method has been split and device-verified. Disabling
            // only 'phone' leaves assembleRelease as an accidental crash path.
            // Keep the same applicationId and signer to preserve all user data.
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        create("phone") {
            initWith(getByName("release"))
            // Phone APK inherits the safer D8-only release settings.
            // Do not re-enable R8 in any installable variant until on-device
            // ART verification passes on the affected Android 16 build.
            isMinifyEnabled = false
            isShrinkResources = false
            matchingFallbacks += listOf("release")
            ndk { abiFilters += "arm64-v8a" }
        }
    }

    lint {
        // AndroidX detector uses an incompatible Kotlin analysis ABI with AGP 8.7.3.
        // Keep all other release checks; the crashing detector cannot inspect even valid code.
        disable += "NullSafeMutableLiveData"
    }

    testOptions {
        // WorkManager uses merged AndroidX resources even in manifest-free Robolectric tests.
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            // Report both STARTED and PASSED: STARTED alone cannot tell whether
            // the last visible Robolectric case completed before a worker hung.
            // Keep every test and assertion, and retain full failure stack traces.
            it.testLogging.events("started", "passed", "failed")
            // Robolectric downloads instrumented Android SDK jars at test
            // runtime, outside Gradle's normal repository resolution. The
            // default repo1.maven.org endpoint returned 404 for five valid
            // i7 artifacts in CI; use Maven Central's canonical endpoint.
            // Keep all SDK variants and assertions enabled, never mask the
            // failure by skipping tests or changing the tested Android API.
            it.systemProperty("robolectric.dependency.repo.url",
                System.getenv("ROBOLECTRIC_REPOSITORY_URL") ?: "https://repo.maven.apache.org/maven2")
            it.systemProperty("robolectric.dependency.repo.id", "mavenCentral")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    kotlinOptions {
        jvmTarget = "21"
        freeCompilerArgs += listOf(
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.compose.foundation.ExperimentalFoundationApi",
        )
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

tasks.named("preBuild").configure { dependsOn(bundleArcade) }


// Native Cubism integration requires the official Core distribution.
// This verification is OPT-IN and never runs during regular APK building,
// so the proven WebGL->Compose compatibility video remains available.
tasks.register("verifyCubismNativePrerequisites") {
    group = "verification"
    description = "Validate local licensed Cubism Native SDK before any NDK integration"
    doLast {
        val sdkPath = providers.gradleProperty("luluNativeSdkDir").orNull
            ?: error("Missing -PluluNativeSdkDir=/absolute/path/to/official/CubismSdkForNative. " +
                "Download the Native SDK from Live2D's official site first. " +
                "The Web Core JS file cannot replace the native Core.")
        val sdkRoot = file(sdkPath)
        check(sdkRoot.isDirectory) { "Cubism Native SDK directory does not exist: $sdkPath" }
        val headerDir = sdkRoot.resolve("Core/include")
        val arm64Lib = sdkRoot.resolve("Core/lib/android/arm64-v8a")
        check(headerDir.isDirectory) { "Official Native Core headers missing: $headerDir" }
        check(arm64Lib.resolve("libLive2DCubismCore.a").isFile) {
            "Licensed Android ARM64 Native Core library missing: $arm64Lib"
        }
        println("Official Cubism Core static library detected for Android ARM64. " +
            "The optional JNI Moc3 probe can now build with -PluluNativeSdkDir; " +
            "GPU rendering and first visible Surface frame are NOT yet implemented.")
    }
}

// The exact R8-generated register failure cannot be caught by JVM unit tests.
// Explicitly reject any accidental R8 re-enable in either installable variant
// before generating another APK that crashes at launch on Android 16.
tasks.register("verifyArtSafeVariants") {
    group = "verification"
    description = "Ensure installed Lulu APK variants do not trigger the known ART VerifyError"
    doLast {
        for (name in listOf("release", "phone")) {
            val variant = android.buildTypes.getByName(name)
            check(!variant.isMinifyEnabled) {
                "Do not publish ${name}: R8 caused ART VerifyError in LuluDeviceToolBridge.respond"
            }
            check(!variant.isShrinkResources) {
                "Do not resource-shrink ${name} while ART-safe packaging is enabled"
            }
        }
    }
}

dependencies {
    // Prebuilt Android libarchive; initialized only during RAR skin import.
    implementation("me.zhanghai.android.libarchive:library:1.1.6")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Optional Vidu avatar viewing, receive-only Tencent RTC.
    implementation("com.tencent.liteav:LiteAVSDK_TRTC:12.9.0.19478")
    // Render the OpenMoji SVG artwork bundled as text assets into local PNGs;
    // no network access or per-icon hand labeling is required at first launch.
    implementation("com.caverock:androidsvg:1.4")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.robolectric:robolectric:4.17")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.webkit:webkit:1.13.0")
    // Opt-in local camera preview for AI video calls; frames are NOT uploaded to the model.
    implementation("androidx.camera:camera-core:1.4.2")
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation("com.amap.api:location:6.5.1")
    implementation("com.belerweb:pinyin4j:2.5.1")
    // Bundled/offline Chinese OCR for verified virtual WeChat header text when A11y omits the title.
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}


// Explicit local self-use packaging. Public workflow output never includes a private pack.
providers.gradleProperty("wanderPrivatePackFile").orNull?.let { path ->
    check(System.getenv("GITHUB_ACTIONS") != "true" && System.getenv("CI").isNullOrEmpty()) {
        "Private Wander assets must not enter shared CI."
    }
    val pack = file(path).canonicalFile
    check(pack.isFile && pack.extension == "zip" && !pack.toPath().startsWith(rootProject.rootDir.canonicalFile.toPath())) {
        "Use an existing private ZIP outside the repository."
    }
    val privateAssets = layout.buildDirectory.dir("generated/wanderSelfUseAssets")
    val stageWanderSelfUse by tasks.registering {
        inputs.file(pack)
        outputs.dir(privateAssets)
        doLast {
            val directory = privateAssets.get().asFile.resolve("wander")
            directory.mkdirs()
            pack.copyTo(directory.resolve("bundled-private.zip"), overwrite = true)
            directory.resolve("self-use.marker").writeText("local only")
        }
    }
    android.sourceSets.getByName("main").assets.srcDir(privateAssets)
    tasks.named("preBuild").configure { dependsOn(stageWanderSelfUse) }
}
