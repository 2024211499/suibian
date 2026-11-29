import java.net.URI

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

val debugApiBaseUrl = providers.gradleProperty("suibianApiBaseUrl").orElse("http://10.0.2.2:8000/").get()
val debugApiUri = URI(debugApiBaseUrl)
require(debugApiUri.scheme in setOf("http", "https") && debugApiUri.host != null &&
    debugApiUri.rawUserInfo == null && debugApiUri.rawQuery == null && debugApiUri.rawFragment == null &&
    debugApiBaseUrl.endsWith("/")) {
    "suibianApiBaseUrl 必须是以 / 结尾的 HTTP(S) 地址"
}

android {
    namespace = "com.suibian.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.suibian.app"
        minSdk = 26          // Android 8.0（技术文档 14.4）
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("String", "API_BASE_URL", "\"http://10.0.2.2:8000/\"")
    }

    buildTypes {
        debug {
            buildConfigField("String", "API_BASE_URL", "\"$debugApiBaseUrl\"")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        buildConfig = true
        compose = true
    }
}

dependencies {
    // UI
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.core.ktx)

    // DI
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.hilt.navigation.compose)

    // 本地数据
    implementation(libs.room.runtime)
    ksp(libs.room.compiler)
    implementation(libs.room.ktx)

    // 网络（Retrofit + OkHttp + SSE + kotlinx.serialization）
    implementation(libs.retrofit)
    implementation(libs.retrofit.kotlinx.serialization)
    implementation(libs.okhttp)
    implementation(libs.okhttp.sse)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)

    // 端侧 OCR（1.2 截图导入，W5）
    implementation(libs.mlkit.text.chinese)

    testImplementation(libs.junit)
    testImplementation(libs.sqlite.jdbc)
}

// TODO(W1): 从 schema/actions.yaml 生成 ActionType 枚举的 Gradle 任务（技术文档 12.1）。
// 生成前 android/.../executor/ActionType.kt 是手写占位，两边的动作集合必须一致。
