import java.util.Properties
import org.gradle.api.GradleException
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("androidx.baselineprofile")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.sonata.android"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }
    ndkVersion = "27.2.12479018"

    val appVersionName = (project.findProperty("sonataVersion") as String?)?.trim().takeIf { !it.isNullOrEmpty() } ?: "1.2.3"
    val appVersionCode = (project.findProperty("sonataVersionCode") as String?)?.toIntOrNull() ?: 10203
    val sonataStatsUrl = (project.findProperty("sonataStatsUrl") as String?)?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: "https://sonata-stats.trwinner9.workers.dev/v1/heartbeat"

    defaultConfig {
        applicationId = "dev.sonata.android"
        minSdk = 33
        targetSdk = 37
        versionCode = appVersionCode
        versionName = appVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "SONATA_STATS_URL", "\"$sonataStatsUrl\"")

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("foss") {
            dimension = "distribution"
            isDefault = true
            applicationIdSuffix = ".foss"
            manifestPlaceholders["appLabel"] = "Sonata FOSS"
            buildConfigField("String", "SONATA_FLAVOR", "\"foss\"")
        }
        create("gms") {
            dimension = "distribution"
            manifestPlaceholders["appLabel"] = "Sonata"
            buildConfigField("String", "SONATA_FLAVOR", "\"gms\"")
        }
    }

    val localKeystorePropsFile = file("${System.getProperty("user.home")}/.config/sonata/keystore.properties")
    val localKeystoreProps = Properties().apply {
        if (localKeystorePropsFile.exists()) {
            localKeystorePropsFile.inputStream().use { load(it) }
        }
    }
    val keystorePath = System.getenv("ANDROID_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
        ?: localKeystoreProps.getProperty("storeFile")?.takeIf { it.isNotBlank() }
    val keystorePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
        ?: localKeystoreProps.getProperty("storePassword")
        ?: ""
    val keystoreAlias = System.getenv("ANDROID_KEY_ALIAS")?.takeIf { it.isNotBlank() }
        ?: localKeystoreProps.getProperty("keyAlias")
        ?: ""
    val keystoreKeyPassword = System.getenv("ANDROID_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
        ?: localKeystoreProps.getProperty("keyPassword")
        ?: ""

    signingConfigs {
        if (keystorePath != null && file(keystorePath).exists()) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = keystorePassword
                keyAlias = keystoreAlias
                keyPassword = keystoreKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            ndk {
                abiFilters += listOf("x86_64")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfigs.findByName("release")?.let { releaseSigning ->
                signingConfig = releaseSigning
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    val hasReleaseSigning = signingConfigs.findByName("release") != null
    val allowUnsignedRelease = (project.findProperty("allowUnsignedRelease") as String?)
        ?.equals("true", ignoreCase = true) == true
    val projectPrefix = "$path:"
    gradle.taskGraph.whenReady {
        val requiresReleaseSigning = allTasks.any { task ->
            task.path.startsWith(projectPrefix) && (
                (task.name.startsWith("assemble", ignoreCase = true) && task.name.endsWith("Release", ignoreCase = true)) ||
                    (task.name.startsWith("bundle", ignoreCase = true) && task.name.endsWith("Release", ignoreCase = true))
                )
        }
        if (requiresReleaseSigning && !hasReleaseSigning && !allowUnsignedRelease) {
            throw GradleException(
                "Release signing configuration is missing. Configure ANDROID_KEYSTORE_PATH " +
                    "(or ~/.config/sonata/keystore.properties) or pass -PallowUnsignedRelease=true explicitly."
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        noCompress += "onnx"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
            // Boa is linked into libsonata_android. cargo-ndk also copies its standalone library.
            excludes += "**/libboa_engine-*.so"
        }
        resources {
            excludes += setOf(
                "META-INF/BCKEY.DSA",
                "META-INF/BCKEY.SF",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/DEPENDENCIES",
            )
        }
    }

    // Omit encrypted dependency metadata block for deterministic, reproducible APK builds.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

androidComponents {
    finalizeDsl { extension ->
        extension.buildTypes.configureEach {
            if (name == "benchmark" || name == "nonMinifiedRelease") {
                ndk {
                    abiFilters += "x86_64"
                }
            }
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

composeCompiler {
    stabilityConfigurationFiles.add(
        layout.projectDirectory.file("compose_compiler_config.conf")
    )
}

baselineProfile {
    automaticGenerationDuringBuild = false
    dexLayoutOptimization = true
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.browser:browser:1.10.0")
    implementation("androidx.webkit:webkit:1.18.0")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    baselineProfile(project(":baselineprofile"))

    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-util")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.palette:palette-ktx:1.0.0")

    // Wear OS Compose Material 3 (compatible with compileSdk = 37 and FOSS single-APK watch support)
    implementation("androidx.wear.compose:compose-material3:1.7.2")
    implementation("androidx.wear.compose:compose-foundation:1.7.2")
    compileOnly("androidx.wear.compose:compose-ui-tooling:1.7.2")
    debugImplementation("androidx.wear.compose:compose-ui-tooling:1.7.2")

    // Google Cast & Wear Data Layer (isolated strictly to the gms distribution flavor)
    "gmsImplementation"("com.google.android.gms:play-services-cast-framework:23.0.0")
    "gmsImplementation"("com.google.android.gms:play-services-wearable:20.0.1")
    "gmsImplementation"("androidx.mediarouter:mediarouter:1.9.1")
    "gmsImplementation"("androidx.fragment:fragment:1.9.2")
    "gmsImplementation"("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.11.0")

    val media3Version = "1.11.1"
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-exoplayer-hls:$media3Version")
    implementation("androidx.media3:media3-exoplayer-dash:$media3Version")
    implementation("androidx.media3:media3-datasource-okhttp:$media3Version")
    implementation("androidx.media3:media3-database:$media3Version")
    implementation("androidx.media3:media3-session:$media3Version")

    implementation("io.coil-kt.coil3:coil-compose:3.7.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.7.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("com.hierynomus:smbj:0.15.0")

    implementation("net.java.dev.jna:jna:5.19.1@aar")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")

    androidTestImplementation(platform("androidx.compose:compose-bom:2026.12.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
