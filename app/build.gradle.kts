import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    // AGP 9 起内置 Kotlin 支持，不再单独应用 org.jetbrains.kotlin.android
    id("com.android.application")
}

android {
    namespace = "com.wujing.app"
    // 本机 SDK 只装了 Android 17（API 37）平台，编译目标与之对齐。
    compileSdk = 37

    defaultConfig {
        applicationId = "com.wujing.app"
        minSdk = 24
        targetSdk = 37
        versionCode = 21
        versionName = "5.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // 只保留真机所需的 arm64，APK 体积精简至约 71MB，安装与分发更稳
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    val keystoreProps = Properties().apply {
        val propsFile = rootProject.file("keystore.properties")
        if (propsFile.exists()) {
            propsFile.inputStream().use { load(it) }
        }
    }
    val releaseStorePath = System.getenv("WUJING_STORE_FILE")
        ?: keystoreProps.getProperty("storeFile")
        ?: "wujing-release.jks"
    val releaseStoreFile = rootProject.file(releaseStorePath)
    val releaseStorePassword = System.getenv("WUJING_STORE_PASSWORD")
        ?: keystoreProps.getProperty("storePassword")
    val releaseKeyAlias = System.getenv("WUJING_KEY_ALIAS")
        ?: keystoreProps.getProperty("keyAlias")
    val releaseKeyPassword = System.getenv("WUJING_KEY_PASSWORD")
        ?: keystoreProps.getProperty("keyPassword")
    val hasReleaseSigning = releaseStoreFile.exists() &&
        !releaseStorePassword.isNullOrBlank() &&
        !releaseKeyAlias.isNullOrBlank() &&
        !releaseKeyPassword.isNullOrBlank()

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    androidResources {
        // 模型必须保持未压缩，否则 ONNX Runtime / LiteRT 无法直接从 assets 读取。
        noCompress += "onnx"
        noCompress += "tflite"
    }

    lint {
        // 离线编译环境未缓存 lint-gradle，关闭 Release 自动 Lint 避免离线阻断
        checkReleaseBuilds = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.9.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.19.2")
    implementation("com.google.ai.edge.litert:litert:1.4.2")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
