plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "id.esimswitch"
    compileSdk = 34

    defaultConfig {
        applicationId = "id.esimswitch"
        minSdk = 28
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    signingConfigs {
        create("fixed") {
            storeFile = file("release.keystore")
            storePassword = "esimswitch"
            keyAlias = "esim"
            keyPassword = "esimswitch"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // keystore tetap -> hash tanda tangan selalu sama di setiap build
            signingConfig = signingConfigs.getByName("fixed")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
