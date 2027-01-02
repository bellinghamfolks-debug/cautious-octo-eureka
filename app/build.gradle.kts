plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val fetchOcrModels by tasks.registering(Exec::class) {
    group = "build setup"
    description = "Fetches and checksums the bundled PP-OCR models"
    workingDir = rootDir
    commandLine("python3", "scripts/fetch_ocr_models.py")
    inputs.file(rootProject.file("scripts/fetch_ocr_models.py"))
    outputs.dir(layout.projectDirectory.dir("src/main/assets/ppocr"))
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(fetchOcrModels)
}

android {
    namespace = "com.abdullah.visionbridge"
    compileSdk = 36

    val stableSigningPassword = System.getenv("VISIONBRIDGE_KEYSTORE_PASSWORD")
    val stableSigningFile = rootProject.file("signing/visionbridge-signing-v1.jks")

    signingConfigs {
        if (!stableSigningPassword.isNullOrBlank() && stableSigningFile.exists()) {
            create("visionbridgeStable") {
                storeFile = stableSigningFile
                storePassword = stableSigningPassword
                keyAlias = "visionbridge"
                keyPassword = stableSigningPassword
            }
        }
    }

    defaultConfig {
        applicationId = "com.abdullah.visionbridge"
        minSdk = 26
        targetSdk = 36
        versionCode = 103
        versionName = "3.18.7"

        ndk {
            abiFilters += "arm64-v8a"
            if (project.hasProperty("visionbridge.emulatorAbi")) {
                abiFilters += "x86"
                abiFilters += "x86_64"
            }
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true
    }

    buildTypes {
        debug {
            signingConfigs.findByName("visionbridgeStable")?.let { signingConfig = it }
            // The same shrinking as the candidate's, for the device tests to run against.
            if (project.hasProperty("visionbridge.shrunk")) {
                isMinifyEnabled = true
                proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro", "proguard-tests.pro")
                testProguardFiles("proguard-tests.pro")
            }
        }
        create("validation") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".stable"
            versionNameSuffix = "-stable-signing-test34"
            // Prefer the stable key. The debug keystore is generated per machine, and on a CI
            // runner that means a new key for every build: Android then refuses to install one
            // candidate over the previous one, and the only way forward is to uninstall and lose
            // the settings and the API key with it. The debug key stays as the fallback so a
            // clone with no signing material can still build.
            signingConfig = signingConfigs.findByName("visionbridgeStable")
                ?: signingConfigs.getByName("debug")
            matchingFallbacks += listOf("debug")
            // Half of the download was code nobody calls, most of it icons: 89 MB became 52.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }


    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}",
            "META-INF/LICENSE.md",
            "META-INF/LICENSE-notice.md"
        )
        jniLibs.useLegacyPackaging = false
    }

    // The libraries' own texts in the two languages of the app, not in eighty.
    androidResources { localeFilters += listOf("ar", "en") }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
        warningsAsErrors = false
    }

    testOptions {
        managedDevices {
            localDevices {
                create("pixel6Api30") {
                    device = "Pixel 6"
                    apiLevel = 30
                    systemImageSource = "aosp-atd"
                }
            }
        }
        unitTests.isIncludeAndroidResources = true
    }

    if (providers.gradleProperty("fieldTrial").isPresent) {
        sourceSets.getByName("test").java.srcDirs("src/trial/java", "src/trialBoth/java")
        sourceSets.getByName("androidTest").assets.srcDir("src/trialDevice/assets")
        sourceSets.getByName("androidTest").java.srcDirs("src/trialDevice/java", "src/trialBoth/java")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.add("-jvm-default=no-compatibility")
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:5.4.0")
    implementation("com.squareup.okhttp3:okhttp-sse:5.4.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.28.0")
    // Google's runtime for language models on the phone: describing, and reading what the small reader cannot.
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.21.0")
    testImplementation("junit:junit:4.13.2")
    // The field trial: the app's own transports on this machine, against the live service. Compiled
    // and run only with -PfieldTrial; see app/src/trial.
    if (providers.gradleProperty("fieldTrial").isPresent) testImplementation("org.robolectric:robolectric:4.16")
    // And its reader: the same classes, with the engine built for this machine instead of a phone.
    if (providers.gradleProperty("fieldTrial").isPresent) testImplementation("com.microsoft.onnxruntime:onnxruntime:1.28.0")
    // A real org.json on the JVM: Android's copy is a stub in local unit tests.
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
