plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.maven.publish)
}

android {
    namespace = "com.velavoice.sdk.sherpa"
    compileSdk = 35

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(project(":vela-common"))
    implementation(project(":vela-whisper"))
    api(files("libs/sherpa-onnx-classes.jar"))
    // Exact ONNX Runtime build the sherpa JNI was linked against (VERS_1.28.2).
    // Never add onnxruntime-android here: it ships a second libonnxruntime.so.
    api(project(":vela-ort"))
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                from(components["release"])
                groupId = "com.velavoice.sdk"
                artifactId = "vela-sherpa"
                version = "1.0.0"
            }
        }
    }
}
