import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 맥 주소·토큰은 APK 에 넣지 않는다. 폰 앱의 «맥과 페어링»(QR 또는 코드)으로 받아
// Android Keystore 로 암호화해 저장한다(PairStore.kt). 맥 쪽은 cli/clipbridge-pair.
// 예전에 쓰던 android/clipbridge.properties·CLIPBRIDGE_TOKEN 빌드 주입은 없앴다(README «예전 빌드에서 옮기기»).

android {
    namespace = "kr.joonlab.clipbridge"
    compileSdk = 36

    defaultConfig {
        applicationId = "kr.joonlab.clipbridge"
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
        // 정보 줄 맨 아래 caption 에만 보인다(머리줄에는 두지 않는다).
        val stamp = SimpleDateFormat("MM-dd HH:mm").apply {
            timeZone = TimeZone.getTimeZone("Asia/Seoul")
        }.format(Date())
        buildConfigField("String", "BUILD_TIME", "\"$stamp\"")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    buildTypes {
        release { isMinifyEnabled = false }
    }
}

// 서비스·리시버·타일은 의존성 없이 돈다. Compose 는 화면(MainActivity·ShareActivity)만 쓴다.
// BOM 2026.08+ 는 compileSdk 37 을 요구하므로 2026.06.01 고정.
dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.12.4")

    // 페어링 QR 읽기: CameraX(미리보기·프레임) + ZXing core(기기 안에서 디코드, 네트워크 없음).
    // ML Kit 은 Google 로 진단 정보를 보내므로 쓰지 않는다.
    implementation("androidx.camera:camera-camera2:1.6.2")
    implementation("androidx.camera:camera-lifecycle:1.6.2")
    implementation("androidx.camera:camera-view:1.6.2")
    implementation("com.google.zxing:core:3.5.3")

    // 보안 기본값 회귀 테스트(JVM). 소스·매니페스트를 읽어 금지 패턴을 찾는다 — src/test 참고
    testImplementation("junit:junit:4.13.2")
    // JVM 단위 테스트에서는 android.jar 의 org.json 이 빈 껍데기라 진짜 구현을 넣는다.
    // wire/ 의 요청·응답 코드를 protocol/fixtures 로 검사할 때 쓴다(ProtocolFixtureTest).
    testImplementation("org.json:json:20250517")
}

// scripts/e2e.sh 가 넘기는 CLIPBRIDGE_E2E_* 환경변수를 테스트 JVM 에 그대로 준다(없으면 E2E 테스트는 건너뛴다).
// 이 값들은 실행 중인 시험 서버를 가리키므로, 그때는 테스트 결과를 캐시에서 꺼내지 않는다.
tasks.withType<Test>().configureEach {
    val e2e = System.getenv().filterKeys { it.startsWith("CLIPBRIDGE_E2E_") }
    e2e.forEach { (k, v) -> environment(k, v) }
    if (e2e.isNotEmpty()) {
        outputs.upToDateWhen { false }
        outputs.cacheIf { false }
    }
}
