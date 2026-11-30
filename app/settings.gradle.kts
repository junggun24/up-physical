// 업 피지컬 Android 앱 프로젝트.
// :core-stream — 골격 스트림 생성 코어 (kotlin-jvm, SDK 불필요 → 단독 테스트 가능)
// :core-capture — 운동 독립 원본 영상/세션 계약과 안전한 로컬 보관
// :app         — Android 원본 영상 수집 (CameraX, 가져오기, 내보내기, 선택적 업로드)
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://devrepo.kakao.com/nexus/content/groups/public/");content { includeGroup("com.kakao.sdk") } }
    }
}

rootProject.name = "upphysical-app"

include(":core-stream")
include(":core-capture")
include(":core-motion")
include(":app")
