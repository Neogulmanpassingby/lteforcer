plugins {
    id("com.android.application")
}

android {
    namespace = "com.example.lteforcer"
    compileSdk = 35 // 네 환경 맞춰라. 너무 낮아도 되고 너무 높아도 됨. 빌드 가능한 숫자.

    defaultConfig {
        applicationId = "com.example.lteforcer"
        minSdk = 26 // LSPosed 쓰는 기기 기준 맞춰. 너무 높일 필요는 없음.
        targetSdk = 35

        versionCode = 1
        versionName = "1.0"

        // 우리는 UI도 필요 없고 권한도 필요 없지만, system_server에 attach될 거라
        // android:exported 이런 건 크게 안 중요.
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
        }
        debug {
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }

    // assets/xposed_init 이 들어가야 하니 sourceSets 확인
    sourceSets {
        getByName("main") {
            assets.srcDirs(listOf("src/main/assets"))
        }
    }

    // Java 8 이상 필요할 수 있어서 그냥 맞춰줌
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
}

dependencies {
    // Xposed/LSPosed API stub
    // 일반적으로는 'compileOnly' 로 넣는다. (실제 런타임은 기기 쪽에서 제공함)
    compileOnly("de.robv.android.xposed:api:82")
    // ↑ 여기 부분은 네가 쓰는 Xposed/LSPosed API jar를 libs/ 밑에 두고 참조하는 패턴.
    // LSPosed GitHub나 기존 모듈 샘플에서 api jar 얻어서 넣으면 된다.

    // 프로젝트에 appcompat과 material 의존성이 있으므로 함께 추가해 줍니다.
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("com.google.android.material:material:1.13.0")
}
