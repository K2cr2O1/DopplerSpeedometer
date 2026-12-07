plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.doppler.speed"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.doppler.speed"
        minSdk = 26
        targetSdk = 36
        versionCode = 20
        versionName = "3.8"
        // 高德 Key 不写进仓库：从 gradle 属性 amap.api.key 或环境变量 AMAP_API_KEY 读取
        manifestPlaceholders["amapApiKey"] = providers.gradleProperty("amap.api.key")
            .orElse(providers.environmentVariable("AMAP_API_KEY"))
            .getOrElse("")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            // 发布签名请自行配置 keystore，仓库不带任何证书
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
}

dependencies {
    // 高德地图（3D 地图 SDK），Key 绑定包名 + SHA1
    implementation("com.amap.api:3dmap:10.0.600")
    // 定位能力（WiFi/基站/离线混合）已内置在 3dmap 包里，无需再引 location
    implementation("org.jetbrains.kotlin:kotlin-stdlib:1.9.24")
    implementation("androidx.core:core:1.13.1")
}
