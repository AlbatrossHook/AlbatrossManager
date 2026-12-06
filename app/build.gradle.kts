plugins {
    alias(libs.plugins.android.application)
}

import java.util.Properties

// release 签名参数：local.properties 优先，其次 RELEASE_* 环境变量。
// 相对文件名按仓库根解析（README 语义），绝对路径原样使用。
// 没有可用 keystore 时 release 回退 debug 签名——本地打包链路（pack_release.py /
// test_matrix 的 open-pack 层）只需要一个已签名、可安装的 release APK；对外发版
// 必须显式配置真实 keystore。密钥/口令不进仓库（local.properties 已被 .gitignore）。
val keystoreProps = Properties()
val keystorePropsFile = rootProject.file("local.properties")
if (keystorePropsFile.exists()) {
    keystorePropsFile.inputStream().use { keystoreProps.load(it) }
}

fun signingValue(key: String): String? =
    (keystoreProps.getProperty(key) ?: System.getenv(key))?.takeIf { it.isNotBlank() }

val releaseStoreFile = rootProject.file(signingValue("RELEASE_STORE_FILE") ?: "qing.jks")
val releaseStorePassword = signingValue("RELEASE_STORE_PASSWORD")
val releaseKeyAlias = signingValue("RELEASE_KEY_ALIAS")
val releaseKeyPassword = signingValue("RELEASE_KEY_PASSWORD")
val releaseSigningReady = releaseStoreFile.isFile &&
    releaseStorePassword != null && releaseKeyAlias != null && releaseKeyPassword != null

android {
    namespace = "qing.albatross.manager"
    compileSdk = libs.versions.compileSdk.get().toInt()
    defaultConfig {
        applicationId = "qing.albatross.manager"
        versionCode = libs.versions.versionCode.get().toInt()
        versionName = libs.versions.versionName.get()
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (releaseSigningReady) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            manifestPlaceholders["appName"] = "DAlbatross"
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 未配置 keystore 时用 debug 签名，保证本地打包链路可跑（否则 AGP 直接报
            // storeFile 不存在）。配置了真实 keystore 时行为不变。
            signingConfig = if (releaseSigningReady) {
                signingConfigs.getByName("release")
            } else {
                logger.warn(
                    "WARNING: release keystore 未配置（期望 ${releaseStoreFile}），" +
                    "release APK 将使用 debug 签名。对外发版请设置 RELEASE_STORE_FILE / " +
                    "RELEASE_STORE_PASSWORD / RELEASE_KEY_ALIAS / RELEASE_KEY_PASSWORD" +
                    "（local.properties 或环境变量）。"
                )
                signingConfigs.getByName("debug")
            }
            manifestPlaceholders["appName"] = "Albatross"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.valueOf(libs.versions.javaVersion.get())
        targetCompatibility = JavaVersion.valueOf(libs.versions.javaVersion.get())
    }
    buildFeatures {
    }
}

val releaseApkRename by tasks.registering {
    doLast {
        val versionNameValue = libs.versions.versionName.get()
        val apkDir = layout.buildDirectory.dir("outputs/apk/release").get().asFile
        if (!apkDir.exists()) return@doLast
        val candidates = listOf(
            "app-release.apk",
            "app-release-unsigned.apk"
        )
        val dest = layout.buildDirectory.file("outputs/apk/release/AlbatrossManager-$versionNameValue.apk").get().asFile
        for (name in candidates) {
            val src = layout.buildDirectory.file("outputs/apk/release/$name").get().asFile
            if (src.exists()) {
                src.copyTo(dest, overwrite = true)
                src.delete()
                break
            }
        }
    }
}

tasks.matching { it.name == "assembleRelease" }.configureEach {
    finalizedBy(releaseApkRename)
}

dependencies {
    compileOnly(files("../lib/albatross.jar"))
    implementation(libs.appcompat)
    implementation(libs.material)
//    implementation(libs.core.ktx)
    implementation(libs.constraintlayout)
    // 视图分页和标签布局
    implementation(libs.viewpager2)
    // 卡片视图
    implementation(libs.cardview)
    implementation(libs.recyclerview)
}