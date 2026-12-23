import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.gms.google-services")
}

// v2.10: Apps Script 큐의 기본값(배포 URL·스크립트 토큰)은 공개 저장소에 두지 않습니다.
//   android-app/local-script.properties (git 제외) 가 있으면 그 값을, 없으면 빈 문자열을 씁니다.
//   앱 화면의 [스크립트] 버튼으로도 넣을 수 있습니다(Prefs 가 우선).
//     scriptUrl=https://script.google.com/macros/s/.../exec
//     scriptToken=...
val scriptProps = Properties()
run {
    val f = rootProject.file("local-script.properties")
    if (f.exists()) f.inputStream().use { input -> scriptProps.load(input) }
}

fun scriptField(key: String): String {
    val raw = scriptProps.getProperty(key) ?: ""
    return "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

android {
    namespace = "com.hoeunworks.coupangbridge"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.hoeunworks.coupangbridge"
        minSdk = 26
        targetSdk = 34
        // 설치된 SDK 와 맞춥니다(빌드 환경이 35.0.0 만 있어 AGP 기본값 34.0.0 다운로드를 피함)
        buildToolsVersion = "35.0.0"
        versionCode = 23
        versionName = "2.14"
        // 공개 저장소에는 실제 값을 두지 않습니다(local-script.properties 또는 앱 화면에서 설정).
        buildConfigField("String", "SCRIPT_URL", scriptField("scriptUrl"))
        buildConfigField("String", "SCRIPT_TOKEN", scriptField("scriptToken"))
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = true
    }

    // Firebase Messaging 이 요구하는 규칙(중복 클래스 정리)
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    // v2.0: FCM 푸시 수신용 (이전에는 외부 라이브러리가 없었습니다)
    implementation("com.google.firebase:firebase-messaging:24.1.0")
    // v2.2: WebSettingsCompat.setRequestedWithHeaderOriginAllowList — X-Requested-With 헤더 차단용
    implementation("androidx.webkit:webkit:1.11.0")
}
