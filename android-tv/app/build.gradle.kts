import java.util.Properties
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Signature de release : mêmes clés que les secrets GitHub (ANDROID_KEYSTORE_* en CI), ou le fichier keystore.properties local.
val ksProps = Properties().apply {
    val f = File(System.getProperty("user.home"), "Desktop/IPTV-Lecteur-Keystore/keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun ks(env: String, key: String): String? = System.getenv(env) ?: ksProps.getProperty(key)
val ksFile = ks("ANDROID_KEYSTORE_FILE", "storeFile")?.let { val a = File(it); if (a.isAbsolute) a else File(System.getProperty("user.home"), "Desktop/IPTV-Lecteur-Keystore/$it") }

android {
    namespace = "com.iptvlecteur.tv"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.iptvlecteur.tv"
        minSdk = 24
        targetSdk = 36
        // la version vient du tag GitHub (-PappVersion=0.2.0) ; versionCode = major*10000 + minor*100 + patch
        val v = (project.findProperty("appVersion") as String?) ?: "0.5.0"
        val n = v.split(".").map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        versionCode = n.getOrElse(0) { 0 } * 10000 + n.getOrElse(1) { 0 } * 100 + n.getOrElse(2) { 0 }
        versionName = v
    }
    signingConfigs {
        if (ksFile != null && ksFile.exists()) create("release") {
            storeFile = ksFile
            storePassword = ks("ANDROID_KEYSTORE_PASSWORD", "storePassword")
            keyAlias = ks("ANDROID_KEY_ALIAS", "keyAlias")
            keyPassword = ks("ANDROID_KEY_PASSWORD", "keyPassword")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    val bom = platform("androidx.compose:compose-bom:2025.12.00")
    implementation(bom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("io.coil-kt.coil3:coil-compose:3.3.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.3.0")
    implementation("com.squareup.okhttp3:okhttp:5.1.0")
    implementation("androidx.media3:media3-exoplayer:1.8.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.8.0")
    implementation("androidx.media3:media3-ui:1.8.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.tvprovider:tvprovider:1.1.0")
    implementation("com.hierynomus:smbj:0.14.0")
    implementation("com.emc.ecs:nfs-client:1.0.3")
    implementation("org.slf4j:slf4j-android:1.7.36")
}
