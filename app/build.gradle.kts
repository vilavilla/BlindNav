plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp") version "1.9.20-1.0.14"
}

android {
    namespace = "com.blindnav.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.blindnav.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 2
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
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

    buildFeatures {
        viewBinding = true
    }

    testOptions {
        unitTests.all {
            // gradlew testDebugUnitTest -DwriteSessionFixture=true regenera la sesión de ejemplo
            it.systemProperty("writeSessionFixture", System.getProperty("writeSessionFixture") ?: "false")
        }
    }
}

dependencies {
    // ============================================
    // CORE ANDROID
    // ============================================
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.10.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.gridlayout:gridlayout:1.0.0")
    implementation("androidx.activity:activity-ktx:1.8.1")
    implementation("androidx.fragment:fragment-ktx:1.6.2")

    // ============================================
    // LIFECYCLE (MVVM)
    // ============================================
    val lifecycleVersion = "2.6.2"
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:$lifecycleVersion")
    implementation("androidx.lifecycle:lifecycle-livedata-ktx:$lifecycleVersion")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:$lifecycleVersion")

    // ============================================
    // CAMERAX (VISION PIPELINE)
    // ============================================
    val cameraXVersion = "1.3.0"
    implementation("androidx.camera:camera-core:$cameraXVersion")
    implementation("androidx.camera:camera-camera2:$cameraXVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraXVersion")
    implementation("androidx.camera:camera-view:$cameraXVersion")

    // ============================================
    // ML KIT - OBJECT DETECTION (OFFLINE)
    // ============================================
    implementation("com.google.mlkit:object-detection:17.0.0")

    // ============================================
    // LITERT / TENSORFLOW LITE (SEGMENTACIÓN DEL PASO DE CEBRA)
    // ============================================
    implementation("org.tensorflow:tensorflow-lite:2.14.0")
    implementation("org.tensorflow:tensorflow-lite-gpu:2.14.0")

    // ============================================
    // ARCORE (SPATIAL ORIENTATION)
    // ============================================
    implementation("com.google.ar:core:1.40.0")

    // ============================================
    // GOOGLE PLAY SERVICES - LOCATION (GPS)
    // ============================================
    implementation("com.google.android.gms:play-services-location:21.0.1")

    // ============================================
    // OPENSTREETMAP - MAPAS Y NAVEGACIÓN OPEN SOURCE
    // ============================================
    implementation("org.osmdroid:osmdroid-android:6.1.18")
    implementation("com.github.MKergall:osmbonuspack:6.9.0")

    // ============================================
    // COROUTINES (ASYNC/NON-BLOCKING)
    // ============================================
    val coroutinesVersion = "1.7.3"
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutinesVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:$coroutinesVersion")

    // ============================================
    // ROOM DATABASE (CHECKPOINT NAVIGATION)
    // ============================================
    val roomVersion = "2.6.1"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    // ============================================
    // TESTING
    // ============================================
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.mockito:mockito-core:5.7.0")
    testImplementation("org.mockito.kotlin:mockito-kotlin:5.1.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:$coroutinesVersion")
    testImplementation("androidx.arch.core:core-testing:2.2.0")

    // Android Instrumented Tests
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.1")
}
