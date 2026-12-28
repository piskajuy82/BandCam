plugins {
    id("com.android.application") version "8.7.3"
    id("org.jetbrains.kotlin.android") version "2.0.21"
}
android {
    namespace = "com.bandcam.app"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    defaultConfig {
        applicationId = "com.bandcam.app"
        minSdk = 29
        targetSdk = 35
        versionCode = 21
        versionName = "1.4.1"
    }
    val signRoot = file(System.getenv("BANDCAM_KEYS") ?: (System.getProperty("user.home") + "/.android/bandcam-sign"))
    for (variant in listOf("debug","release")) {
        val keyFile = signRoot.resolve("$variant/android.p12")
        if (keyFile.exists()) {
            val identity = signingConfigs.create("bandcam" + variant) {
                storeFile = keyFile
                storeType = "PKCS12"
                val localPass = signRoot.resolve("$variant/store.pass").readText().trim()
                storePassword = localPass
                keyPassword = localPass
                keyAlias = "bandcam"
            }
            buildTypes.getByName(variant).signingConfig = identity
        }
    }
    flavorDimensions += "transport"
    productFlavors {
        create("mock") { dimension = "transport" }
        create("xiaomi") { dimension = "transport" }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("androidx.activity:activity:1.9.3")
    for (module in listOf("camera-core","camera-camera2","camera-lifecycle","camera-view","camera-video"))
        implementation("androidx.camera:$module:1.4.2")
    add("xiaomiImplementation",fileTree("libs") { include("xms-wearable-lib_*.aar") })
}
