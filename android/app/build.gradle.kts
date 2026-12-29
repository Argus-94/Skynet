plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val licenseAssets = tasks.register<Sync>("licenseAssets") {
    from(rootProject.file("..")) {
        include("LICENSE", "LICENSES/**")
    }
    into(layout.buildDirectory.dir("generated/licenseAssets"))
}

// Внутренняя константа адреса Manus API для пресета Cue. Пользователю
// в интерфейсе не показывается; при необходимости меняется одной правкой.
val cueGatewayBaseUrl = "https://api.manus.ai"

android {
    buildFeatures {
        buildConfig = true
    }
    defaultConfig {
        buildConfigField("String", "CUE_GATEWAY_BASE_URL", "\"" + cueGatewayBaseUrl + "\"")
    }
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/licenseAssets"))
    namespace = "com.skyphone.overlay"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.skyphone.overlay"
        minSdk = 33
        targetSdk = 36
        versionCode = 31
        versionName = "0.3.27"
        // sherpa-onnx/piper-phonemize тянут .so всех ABI; устройству владельца
        // нужны arm64 (+ arm32 для старых). x86 из AAR не пакуем — минус размер APK.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            isDebuggable = true
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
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
            merges += "META-INF/xposed/*"
        }
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    compileOnly("io.github.libxposed:api:101.0.1")
    implementation("io.github.libxposed:service:101.0.0") {
        // The 101 service and its Binder interface contain only Java bytecode.
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
    }
    implementation("androidx.browser:browser:1.8.0")
    implementation("androidx.core:core-ktx:1.15.0")
    // 0.3.25: настоящий OnBackPressedDispatcher (framework его не даёт, а
    // голый OnBackInvokedCallback на устройстве владельца не доставлял
    // системный «назад» — см. MainActivity.onBackPressed).
    implementation("androidx.activity:activity:1.9.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("io.getstream:stream-webrtc-android:1.3.10")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Локальная офлайн-модель на устройстве (LLM Inference).
    implementation("com.google.mediapipe:tasks-genai:0.10.20")
    // Встроенные офлайн-голоса Piper (женский/мужской) для озвучки ответов:
    // sherpa-onnx (Apache-2.0) — нативный синтез VITS из assets, piper-phonemize
    // (MIT) — фонемизация русского текста. AAR лежат в app/libs (источники и
    // SHA-256 — в README-RU.md и в ai/BundledTts.kt).
    implementation(files("libs/sherpa-onnx-v2.0.1.aar"))
    implementation(files("libs/piper-phonemize-1.6.1.aar"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    // Реальные Android-классы (SpeechRecognizer/TextToSpeech/Service) на JVM:
    // тени Robolectric поверх настоящего кода голосового цикла.
    testImplementation("org.robolectric:robolectric:4.16.1")
}

tasks.named("preBuild") { dependsOn(licenseAssets) }

// Robolectric-тени SDK 36 требуют Java 21 на тестовом процессе и не
// поддерживают linux-aarch64 (дословно проверено прогонами 2026-12-28:
// "Android SDK 36 requires Java 21 (have Java 17)" и "The Robolectric
// native runtime is not supported on Linux (aarch64)"). Поэтому: если
// JDK 21 доступен toolchain'ом — тесты идут под ним (сборка приложения
// остаётся на JDK 17); Robolectric-класс исключается из прогона там, где
// тени заведомо не стартуют (нет JDK 21 или ARM-хост). На x86_64 с JDK 21
// сценарии VoiceChainRobolectricTest выполняются поверх настоящих классов.
tasks.withType<Test> {
    val arch = System.getProperty("os.arch") ?: ""
    val isArmHost = arch.contains("aarch64") || arch.contains("arm", ignoreCase = true)
    val j21 = javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
    if (j21.isPresent()) {
        javaLauncher.set(j21)
    }
    if (isArmHost || !j21.isPresent()) {
        exclude("**/VoiceChainRobolectricTest.class")
    }
}
