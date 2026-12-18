plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.xiaomi.stockwidget"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.xiaomi.stockwidget"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // Zero runtime third-party dependencies so :widgetProvider stays well under Xiaomi's 35MB PSS cap.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
