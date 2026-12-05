plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.kapt")
}

val hasKeystore = System.getenv("KEYSTORE_PATH") != null

android {
    namespace = "com.sinkeyboard"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.sinkeyboard"
        minSdk = 24
        targetSdk = 36
        versionCode = 261203
        versionName = "1.0.0"
    }

    signingConfigs {
        create("release") {
            if (hasKeystore) {
                storeFile = file(System.getenv("KEYSTORE_PATH"))
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = true
            // Native debug symbols -> fixes Play Console "no debug symbols" warning
            ndk {
                debugSymbolLevel = "SYMBOL_TABLE"
            }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (hasKeystore) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        compose = true
    }
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.15"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    packaging {
        resources.excludes.add("/META-INF/{AL2.0,LGPL2.1}")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    // Inline autofill chips (email/password suggestions from the autofill service)
    implementation("androidx.autofill:autofill:1.1.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.4")
    implementation("androidx.activity:activity-compose:1.9.1")
    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("androidx.savedstate:savedstate-ktx:1.2.1")
    implementation("androidx.core:core-splashscreen:1.0.1")

    // EmojiCompat: downloadable Noto Color Emoji font (Unicode 15.x)
    // Allows modern emojis to render on any Android 7+ device without
    // waiting for a system update. Font downloaded once from Google Fonts.
    implementation("androidx.emoji2:emoji2:1.4.0")
    implementation("androidx.emoji2:emoji2-bundled:1.4.0")
    implementation("androidx.emoji2:emoji2-views:1.4.0")
    // Required alongside emoji2-views for EmojiTextView/EmojiEditText to
    // actually swap in EmojiCompat's glyphs — without it those widgets
    // compile fine but silently render plain system-font emoji, which is
    // why the emoji grid never picked up the bundled Noto Color Emoji font
    // even though emoji2-bundled was already present.
    implementation("androidx.emoji2:emoji2-views-helper:1.4.0")

    // Room: local database used to store the user's personal word dictionary
    // (learned words from typing) so they can be suggested again later.
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    kapt("androidx.room:room-compiler:2.6.1")
}
