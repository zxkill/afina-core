import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val releaseRepository = providers.gradleProperty("afinaReleaseRepository").orElse("zxkill/afina-core").get()
require(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+").matches(releaseRepository))
val releaseKeystore = providers.environmentVariable("AFINA_KEYSTORE_FILE").orNull

// The upstream Android AAR lacks the incremental GigaAM v4 model type.
val sherpaAar = rootProject.file("../../third_party/sherpa-onnx-gigaam.aar")
val verifySherpa by tasks.registering {
    inputs.file(sherpaAar)
    doLast {
        val hash = MessageDigest.getInstance("SHA-256").digest(sherpaAar.readBytes())
        check(hash.joinToString("") { "%02x".format(it) } ==
            "cb29462b1f9ff4425266ca1f5ad0b91482bc1ea31ce446ddcb17a46dfab704df") {
            "SHA-256 mismatch for sherpa-onnx-gigaam.aar"
        }
    }
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(verifySherpa) }

android {
    namespace = "dev.afina.core"
    compileSdk = 35
    sourceSets.getByName("main").assets.srcDir(rootProject.file("../../modules"))

    defaultConfig {
        applicationId = "dev.afina.core"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        minSdk = 28
        targetSdk = 35
        versionCode = 110
        versionName = "0.7.33"
        buildConfigField("String", "RELEASE_REPOSITORY", "\"$releaseRepository\"")
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }

    signingConfigs {
        if (releaseKeystore != null) {
            create("official") {
                storeFile = file(releaseKeystore)
                storePassword = providers.environmentVariable("AFINA_KEYSTORE_PASSWORD").get()
                keyAlias = "afina"
                keyPassword = storePassword
            }
        }
    }

    testBuildType = "e2e"
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("official")
        }
        create("e2e") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".e2e"
            versionNameSuffix = "-e2e"
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            // BouncyCastle ships multi-release metadata that Android does not need.
            excludes += listOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/versions/9/module-info.class",
            )
        }
        jniLibs {
            useLegacyPackaging = true
            // Both sherpa-onnx and the ONNX Runtime Java AAR carry an
            // ORT native library. Resolve the duplicate explicitly; the sherpa
            // build is the one used by the speech engines.
            pickFirsts += "**/libonnxruntime.so"
            // PyTorch Lite, ExecuTorch and the speech engines share the FBJNI
            // and C++ runtimes.
            pickFirsts += listOf(
                "**/libfbjni.so",
                "**/libc++_shared.so",
            )
        }
    }
}

dependencies {
    implementation(files(sherpaAar))
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.28.0")
    implementation("net.java.dev.jna:jna:5.13.0@aar")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.fragment:fragment-ktx:1.7.1")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.2")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("com.google.android.material:material:1.12.0")

    // In-process Silero Local. Model files stay in external app files, not the APK.
    // The Maven AAR supplies both the Lite Java API and 16 KB-aligned JNI.
    implementation("de.voize.pytorch:pytorch_android_lite:2.8.2") {
        exclude(group = "com.facebook.fbjni", module = "fbjni-java-only")
    }
    implementation("com.facebook.fbjni:fbjni:0.7.0")
    implementation("org.pytorch:executorch-android:1.5.1")
    implementation("com.facebook.soloader:soloader:0.10.5")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")

    // Per-install self-signed TLS certificate generation (no predeployed key).
    implementation("org.bouncycastle:bcpkix-jdk18on:1.78.1")
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")

    implementation("io.ktor:ktor-server-core-jvm:2.3.12")
    implementation("io.ktor:ktor-server-cio-jvm:2.3.12")
    implementation("io.ktor:ktor-server-content-negotiation-jvm:2.3.12")
    implementation("io.ktor:ktor-serialization-kotlinx-json-jvm:2.3.12")
    implementation("io.ktor:ktor-server-websockets-jvm:2.3.12")
    implementation("io.ktor:ktor-server-auth-jvm:2.3.12")
    implementation("io.ktor:ktor-server-status-pages-jvm:2.3.12")
    implementation("io.ktor:ktor-server-call-logging-jvm:2.3.12")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}
