import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

/**
 * 固定签名密钥：从 local.properties 读取（该文件已在 .gitignore 中，不入库）。
 * 密钥文件 /vol2/1000/build/keys/ldl-release.keystore 的证书与历史 debug 签名同源，
 * SHA-256 = 5DD4:9849:...:7E55:1C56，保证已安装用户可继续覆盖升级。
 * 找不到密钥时回退 Gradle 默认 debug 签名，不阻断本地构建。
 */
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val fixedStorePath: String = localProps.getProperty("ldl.storeFile").orEmpty()
val hasFixedKey: Boolean = fixedStorePath.isNotBlank() && file(fixedStorePath).isFile
// 发布保险阀：local.properties 写 ldl.requireFixedKey=true 时，缺密钥直接中断构建，
// 避免误发签名不一致的包导致老用户无法覆盖升级。
if (localProps.getProperty("ldl.requireFixedKey").orEmpty().toBoolean() && !hasFixedKey) {
    error("[signing] ldl.requireFixedKey=true 但未找到固定签名密钥：$fixedStorePath")
}

android {
    namespace = "io.github.lookmm.ldlproxy"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.github.lookmm.ldlproxy"
        minSdk = 24
        targetSdk = 34
        versionCode = 24
        versionName = "0.5.20"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        create("fixed") {
            if (hasFixedKey) {
                storeFile = file(fixedStorePath)
                storePassword = localProps.getProperty("ldl.storePassword")
                keyAlias = localProps.getProperty("ldl.keyAlias")
                keyPassword = localProps.getProperty("ldl.keyPassword")
            }
        }
    }

    buildTypes {
        // debug 与 release 统一走固定密钥，产物签名一致
        getByName("debug") {
            if (hasFixedKey) signingConfig = signingConfigs.getByName("fixed")
        }
        getByName("release") {
            isMinifyEnabled = false
            if (hasFixedKey) signingConfig = signingConfigs.getByName("fixed")
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

gradle.taskGraph.whenReady {
    if (hasFixedKey) {
        logger.lifecycle("[signing] 已启用固定签名密钥: " + fixedStorePath)
    } else {
        logger.warn("[signing] 未找到固定签名密钥，回退默认 debug 签名，发布前请检查 local.properties")
    }
}

dependencies {
    implementation(files("libs/libbox-arm64.aar"))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.camera:camera-core:1.3.4")
    implementation("androidx.camera:camera-camera2:1.3.4")
    implementation("androidx.camera:camera-lifecycle:1.3.4")
    implementation("androidx.camera:camera-view:1.3.4")
}
