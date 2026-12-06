plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.eso.systembridge"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.eso.systembridge"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")
}
