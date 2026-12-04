import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

//Release signing key: keystore.properties in the project root (not in git, see keystore.properties.example).
//Without it, debug builds use the standard Android debug key and release builds come out unsigned.
val keyProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val hasKey = keyProps.getProperty("storeFile")?.let { rootProject.file(it).exists() } == true

android {
    namespace = "triple.recorder"
    compileSdk = 34

    defaultConfig {
        applicationId = "triple.recorder"
        minSdk = 29
        targetSdk = 34
        versionCode = 10
        versionName = "1.4.0"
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
            //same key for debug and release, so either installs over the other on the phone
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
        //interface members with a body become real Java default methods: an implementing class compiled
        //before a new default member was added can never fail with AbstractMethodError
        freeCompilerArgs += "-Xjvm-default=all"
    }
    buildFeatures {
        buildConfig = true
    }
    //the phone-watch protocol (common/), compiled into both this app and the watch app (wear/)
    sourceSets {
        getByName("main").java.srcDir("../common/src/main/java")
    }
}

dependencies {
    //the Wearable Data Layer: messages and channels to the watch app (Galaxy Watch, Wear OS)
    implementation("com.google.android.gms:play-services-wearable:18.1.0")
    testImplementation("junit:junit:4.13.2")
}
