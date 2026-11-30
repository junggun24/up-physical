import java.net.URI

plugins {
    id("com.android.application")
    kotlin("android")
    kotlin("plugin.compose")
    kotlin("plugin.serialization")
}

val kakaoNativeKey=providers.gradleProperty("KAKAO_NATIVE_APP_KEY").orElse(providers.environmentVariable("KAKAO_NATIVE_APP_KEY")).orElse("").get().trim()
val kakaoApiOrigin=providers.gradleProperty("KAKAO_API_ORIGIN").orElse(providers.environmentVariable("KAKAO_API_ORIGIN")).orElse("").get().trim()
require(kakaoNativeKey.isEmpty()||kakaoNativeKey.matches(Regex("[0-9a-fA-F]{32}"))){"KAKAO_NATIVE_APP_KEY must be a native client key (32 hexadecimal characters)"}
val validKakaoOrigin=runCatching{val u=URI(kakaoApiOrigin);u.scheme=="https"&&u.host!=null&&u.rawUserInfo==null&&u.rawPath in listOf("","/")&&u.rawQuery==null&&u.rawFragment==null&&(u.port==-1||u.port in 1..65535)}.getOrDefault(false)
require(kakaoApiOrigin.isEmpty()||validKakaoOrigin){"KAKAO_API_ORIGIN must be an HTTPS origin without path, credentials, query or fragment"}
fun buildStringLiteral(value:String)="\""+value.map{when(it){'\\'->"\\\\";'\"'->"\\\"";else->if(it.code<32)"\\u%04x".format(it.code)else it.toString()}}.joinToString("")+"\""

android {
    namespace = "com.upphysical.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.upphysical.app"
        testInstrumentationRunner = "com.upphysical.app.pose.HdrFixtureInstrumentation"
        minSdk = 26
        targetSdk = 36
        versionCode = 27
        versionName = "0.14.3"

        // 백엔드 주소: 에뮬레이터에서 호스트 머신은 10.0.2.2.
        // 실기기는 같은 와이파이의 맥 IP로 바꾼다 (RUN.md 참조).
        buildConfigField("String", "API_BASE_URL", "\"http://10.0.2.2:8080\"")
        buildConfigField("String","KAKAO_NATIVE_APP_KEY",buildStringLiteral(kakaoNativeKey))
        buildConfigField("String","KAKAO_API_ORIGIN",buildStringLiteral(kakaoApiOrigin))
        manifestPlaceholders["kakaoRedirectScheme"]=if(kakaoNativeKey.isEmpty())"kakao-disabled" else "kakao$kakaoNativeKey"
        resValue("bool","kakao_login_enabled",(kakaoNativeKey.isNotEmpty()&&validKakaoOrigin).toString())
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        // JBR 21 compiler emits JVM 17 bytecode, matching the pure JVM modules.
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        jvmToolchain(21)
        compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
    }
}

dependencies {
    implementation("com.kakao.sdk:v2-user:2.26.0")
    implementation(project(":core-stream"))
    implementation(project(":core-capture"))
    implementation(project(":core-motion"))
    implementation("com.google.mediapipe:tasks-vision:1.2.2")
    val filamentVersion = "1.68.5"
    implementation("com.google.android.filament:gltfio-android:$filamentVersion")
    implementation("com.google.android.filament:filament-android:$filamentVersion")
    val media3Version = "1.8.0"
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-transformer:$media3Version")

    // Keep the verified cached CameraX release; recording is ordinary device-supported FPS.
    val cameraVersion = "1.3.4"
    implementation("androidx.camera:camera-camera2:$cameraVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraVersion")
    implementation("androidx.camera:camera-video:$cameraVersion")
    implementation("androidx.camera:camera-view:$cameraVersion")

    implementation(platform("androidx.compose:compose-bom:2025.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("androidx.core:core-ktx:1.17.0")

    implementation("com.squareup.okhttp3:okhttp:5.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    testImplementation(kotlin("test"))
}
