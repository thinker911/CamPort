import java.util.Properties

plugins {
    id("com.android.application")
}

android {
    namespace = "com.thinker91130.camport"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "com.thinker91130.camport"
        minSdk = 26
        targetSdk = 35
        /* 0.3.23 原样重发：等时取流逻辑回到 v0.3.23 的实现，包号继续往上排，
           保证能覆盖安装到 0.3.45 之前的任何一版 */
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
        versionCode = 102
        versionName = "1.0.2"
    }

    signingConfigs {
        create("release") {
            val propsFile = rootProject.file("keystore.properties")
            if (propsFile.exists()) {
                val props = Properties()
                propsFile.inputStream().use { props.load(it) }
                storeFile = file(props.getProperty("storeFile"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    /* v0.3.23 当年是把 .so 直接放进 jniLibs 的（已经在 0.3.24 之后改成从 C 源码现编）。
       这里改成用 CMake 从同一份 0.3.23 的 uvc_isoc.c 现编，避免用到的 .so 与源码不一致。 */
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    /* 成熟 UVC 取流栈（libuvc/libusb 预编译，arm64-v8a + armeabi-v7a）。
       仅 UVC 摄像头/内窥镜通路使用；采集卡 bulk 仍走自研 JNI。 */
    implementation("org.uvccamera:lib:0.0.13")
}

