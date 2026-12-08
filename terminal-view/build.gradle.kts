plugins {
    id("com.android.library")
}

android {
    namespace = "com.termux.view"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    // 与 :app 一致：本容器默认 NDK 27 工具链残缺，指向已完整安装的 29.0.14206865。
    ndkVersion = "29.0.14206865"

    defaultConfig {
        minSdk = 26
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
        // 与 :app 的 JDK 21 构建保持一致：JDK 21 已弃用 source/target 8，会在编译期刷警告。
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.annotation:annotation:1.3.0")
    api(project(":terminal-emulator"))
}
