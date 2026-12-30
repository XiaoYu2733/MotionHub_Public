import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

val buildVersionName: String = run {
    val format = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
    format.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
    format.format(Date())
}
val buildVersionCode: Int = buildVersionName.take(10).toInt()

// 排除原版 graphics-path：它在 Dalvik 上静态加载 libandroidx.graphics.path.so，
// Xposed 宿主进程找不到模块原生库会闪退；改用 app/src/main/java/androidx/graphics/path 下的纯 Kotlin 实现。
configurations.configureEach {
    exclude(group = "androidx.graphics", module = "graphics-path")
}

android {
    namespace = "com.haifeng.motionhub"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        // 模块包名按需求固定为 com.haifeng.motionHub
        applicationId = "com.haifeng.motionHub"
        minSdk = 27
        targetSdk = 36
        versionCode = buildVersionCode
        versionName = buildVersionName
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    androidResources {
        // 模块资源会注入到快手进程，换一个包 ID 避免与宿主 0x7f 冲突
        additionalParameters.addAll(listOf("--allow-reserved-package-id", "--package-id", "0x6a"))
    }

    packaging {
        // DexKit 原生库需要以文件形式存在，供宿主进程 System.load 加载
        jniLibs.useLegacyPackaging = true
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    compileOnly(libs.libxposed.api)
    ksp(project(":annotation-scanner"))
    implementation(libs.dexkit)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.miuix.preference.android)
    implementation(libs.miuix.blur.android)
    implementation(libs.fastkv)
    implementation(libs.miuix.ui.android)
}
