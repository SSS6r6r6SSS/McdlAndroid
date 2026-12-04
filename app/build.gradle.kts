import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 私有签名材料保存在项目源码之外；可通过 MCDL_SIGNING_PROPERTIES 指定其他位置。
val signingFile = file(System.getenv("MCDL_SIGNING_PROPERTIES")
    ?: rootProject.file("../android-signing/signing.properties").absolutePath)
val signingValues = Properties().apply {
    if (signingFile.isFile) signingFile.inputStream().use { load(it) }
}

android { namespace = "hk.xbu.mcdl"; compileSdk = 35
    defaultConfig { applicationId = "hk.xbu.mcdl"; minSdk = 26; targetSdk = 35; versionCode = 12; versionName = "1.7.1" }
    signingConfigs {
        if (signingFile.isFile) create("privateRelease") {
            storeFile = signingFile.parentFile.resolve(signingValues.getProperty("storeFile"))
            storePassword = signingValues.getProperty("storePassword")
            keyAlias = signingValues.getProperty("keyAlias")
            keyPassword = signingValues.getProperty("keyPassword")
            enableV1Signing = true
            enableV2Signing = true
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildTypes {
        getByName("debug") {
            if (signingFile.isFile) signingConfig = signingConfigs.getByName("privateRelease")
        }
        getByName("release") {
            if (signingFile.isFile) signingConfig = signingConfigs.getByName("privateRelease")
        }
    }
}
// 禁止缺失签名材料时悄悄产出未签名 release 安装包。
tasks.configureEach {
    if (name == "preReleaseBuild") doFirst {
        check(signingFile.isFile) { "缺少私有签名配置，请设置 MCDL_SIGNING_PROPERTIES" }
    }
}

kotlin { jvmToolchain(17) }

android { buildFeatures { compose = true; buildConfig = true } }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.navigation:navigation-compose:2.8.5")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("io.noties.markwon:core:4.6.2")
    implementation("io.noties.markwon:html:4.6.2")
    testImplementation("junit:junit:4.13.2")
    implementation("io.noties.markwon:ext-tables:4.6.2")
    implementation("io.noties.markwon:ext-strikethrough:4.6.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
