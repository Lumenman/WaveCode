import java.util.Properties

plugins { id("com.android.application") }

// ключ автора лежит вне проекта; без него сборка подписывается отладочным ключом
val keyDir = File(System.getProperty("user.home"), "WaveCode-key")
val keyFile = File(keyDir, "key.properties")

android {
    namespace = "app.wavecode"
    compileSdk = 37
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "app.wavecode"
        minSdk = 29
        targetSdk = 37
        versionCode = 25
        versionName = "1.1"
    }
    if (keyFile.exists()) signingConfigs.create("release") {
        val secret = Properties().apply { keyFile.inputStream().use { load(it) } }.getProperty("password")
        storeFile = File(keyDir, "wavecode.p12")
        storePassword = secret
        keyAlias = "wavecode"
        keyPassword = secret
    }
    buildTypes { release { signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}

dependencies { implementation(project(":core")) }
