import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

//The watch app (Galaxy Watch, Wear OS 3 and later). It must carry the phone app's application id and be signed
//with the phone app's key: the Wearable Data Layer connects only apps that match in both.
val keyProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val hasKey = keyProps.getProperty("storeFile")?.let { rootProject.file(it).exists() } == true

android {
    namespace = "triple.recorder.wear"
    compileSdk = 34

    defaultConfig {
        applicationId = "triple.recorder"
        minSdk = 30
        targetSdk = 34
        versionCode = 11
        versionName = "1.4.1"
    }

    signingConfigs {
        if (hasKey) create("release") {
            storeFile = rootProject.file(keyProps.getProperty("storeFile"))
            storePassword = keyProps.getProperty("storePassword")
            keyAlias = keyProps.getProperty("keyAlias")
            keyPassword = keyProps.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasKey) signingConfig = signingConfigs.getByName("release")
        }
        debug {
            if (hasKey) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += "-Xjvm-default=all"
    }
    buildFeatures {
        buildConfig = true
    }
    //the phone-watch protocol, shared with the phone app
    sourceSets {
        getByName("main").java.srcDir("../common/src/main/java")
    }
}

dependencies {
    implementation("com.google.android.gms:play-services-wearable:18.1.0")
    testImplementation("junit:junit:4.13.2")
}
