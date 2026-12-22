plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.riscvforge.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.riscvforge.app"
        minSdk = 28
        // 故意设为 28：Android 10+ 只对 targetSdk>=29 的 App 禁止
        // 执行可写目录（filesDir）里的二进制。我们的引擎是运行时下载到
        // filesDir 再 exec 的，所以必须保持 targetSdk 28（与 Termux 同理）。
        targetSdk = 28
        versionCode = 3
        versionName = "0.3.0"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { viewBinding = true }

    // targetSdk 故意保持 28（Android 10+ 才允许执行 filesDir 里的引擎），
    // Google Play 的 targetSdk 检查会报 ExpiredTargetSdkVersion 致命错误，
    // 这里关掉 lint 的 release 阻断（不发布到 Play Store，不受其要求约束）。
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    // 引擎包作为 assets 打进 APK（可选，默认走下载）
    // AGP 8 里 aaptOptions 已改名为 androidResources
    androidResources { noCompress += listOf("zip", "gz", "xz") }
    packaging {
        jniLibs { useLegacyPackaging = true }
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")

    testImplementation("junit:junit:4.13.2")
}
