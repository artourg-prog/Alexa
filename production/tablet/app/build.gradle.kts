import java.util.Properties

plugins {
    id("com.android.application")
}

// The shop database's address and PUBLIC key come from local.properties (direct.url, direct.publicKey), never from Git.
val directProps = Properties().apply { rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) } }

android {
    buildFeatures { buildConfig = true }
    namespace = "com.tailorshop.counter"
    compileSdk = 36
    ndkVersion = "28.2.13676358"
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }

    defaultConfig {
        applicationId = "com.tailorshop.counter"
        minSdk = 30
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild { cmake { arguments += "-DCMAKE_BUILD_TYPE=Release" } }
        targetSdk = 36
        versionCode = 144
        versionName = "144"
        buildConfigField("String", "DIRECT_URL", "\"" + directProps.getProperty("direct.url", "") + "\"")
        buildConfigField("String", "DIRECT_PUBLIC_KEY", "\"" + directProps.getProperty("direct.publicKey", "") + "\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        // Side-loaded debug build: `run-as` lets the Mac drop the key into private storage.
        debug { }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("com.alphacephei:vosk-android:0.3.75@aar")
    implementation("com.squareup.okhttp3:okhttp:4.10.0") // 116: the database push (ShopSignal), as Active Orders
    implementation("net.java.dev.jna:jna:5.13.0@aar")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("junit:junit:4.13.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303") // real org.json for the queue-file tests (Android's is a stub on the JVM)
}
