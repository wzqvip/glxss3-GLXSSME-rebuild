plugins { id("com.android.application") version "8.7.3" }

android {
    namespace = "com.wzqvip.voltagebar"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.wzqvip.voltagebar"
        minSdk = 34
        targetSdk = 35
        versionCode = 2
        versionName = "1.1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies { compileOnly("de.robv.android.xposed:api:82") }
