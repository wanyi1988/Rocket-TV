import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val buildNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1

// Datos públicos del proyecto de Supabase (la clave "anon" está pensada para ir dentro de la app;
// los datos de cada usuario los protege la base de datos con sus reglas de acceso).
val cloud = Properties().apply {
    val f = file("cloud.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.juan.saltv"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.juan.saltv"
        minSdk = 22
        targetSdk = 34
        versionCode = buildNumber
        versionName = "1.0.$buildNumber"
        buildConfigField("String", "SUPABASE_URL", "\"${cloud.getProperty("url", "")}\"")
        buildConfigField("String", "SUPABASE_KEY", "\"${cloud.getProperty("key", "")}\"")
    }

    // Clave fija para que cada versión nueva se instale encima de la anterior
    // sin perder la lista ni el progreso.
    signingConfigs {
        create("home") {
            storeFile = file("home.keystore")
            storePassword = "saltv123"
            keyAlias = "saltv"
            keyPassword = "saltv123"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("home")
        }
        debug {
            signingConfig = signingConfigs.getByName("home")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { buildConfig = true }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.coil-kt:coil:2.7.0")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("com.google.zxing:core:3.5.3")
}
