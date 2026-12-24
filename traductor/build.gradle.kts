plugins {
    id("com.android.application")
}

android {
    namespace = "com.tuusuario.traductorlive"
    compileSdk = 34
    // NDK fijo para que GitHub Actions compile whisper.cpp igual siempre.
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.tuusuario.traductorlive"
        minSdk = 29
        targetSdk = 34
        versionCode = 6
        versionName = "2.3"

        // Redmi y casi todo Android actual es arm64; v7a por si acaso.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
        externalNativeBuild {
            cmake {
                cppFlags += "-O3"
            }
        }
    }

    signingConfigs {
        create("release") {
            val keystorePath = System.getenv("KEYSTORE_PATH")
            if (!keystorePath.isNullOrBlank()) {
                storeFile = file(keystorePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS") ?: "hfmanager"
                keyPassword = System.getenv("KEY_PASSWORD") ?: System.getenv("KEYSTORE_PASSWORD")
                storeType = "PKCS12"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false  // R8 rompio ML Kit en 2.0 (NPE interno); sin ofuscar
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("release")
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

    // Whisper en el celular: whisper.cpp oficial v1.9.6 (el workflow lo
    // clona en src/main/cpp/whisper.cpp antes de compilar).
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    // Inglés -> español offline en el celular (gratis, sin cuenta).
    implementation("com.google.mlkit:translate:17.0.3")
    implementation(libs.okhttp)
}
