import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Настройки подписи release-сборки берутся из ../keystore.properties (демо-ключ лежит в ../keystore/).
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// Версия приложения: из gradle.properties; можно переопределить через -PversionName=... -PversionCode=...
val appVersionName: String = (project.findProperty("versionName") as String?)?.takeIf { it.isNotBlank() }
    ?: (project.findProperty("SADOK_VERSION_NAME") as String?) ?: "1.2"
val appVersionCode: Int = (project.findProperty("versionCode") as String?)?.toIntOrNull()
    ?: (project.findProperty("SADOK_VERSION_CODE") as String?)?.toIntOrNull() ?: 1

// Репозиторий GitHub, из релизов которого приложение берёт обновления ("владелец/репозиторий").
val updateRepo: String = (project.findProperty("updateRepo") as String?)?.takeIf { it.isNotBlank() }
    ?: (project.findProperty("SADOK_UPDATE_REPO") as String?) ?: "Vayse-cod/sadok"

android {
    namespace = "ru.sadok.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "ru.sadok.app"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
        buildConfigField("String", "UPDATE_REPO", "\"$updateRepo\"")
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        create("release") {
            if (keystoreProps.getProperty("storeFile") != null) {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.10.1")
    // Офлайн-агроном: LiteRT (runtime TFLite-модели PlantVillage на устройстве, без сети и ключей API)
    implementation("com.google.ai.edge.litert:litert:1.4.1")
    // FileProvider для снимка с камеры (агроном)
    implementation("androidx.core:core-ktx:1.15.0")
    testImplementation("junit:junit:4.13.2")
}
