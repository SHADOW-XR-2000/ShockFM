plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.shockfm.files"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.shockfm.files"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
    }

    // Постоянный ключ в репозитории: подпись одинаковая при каждой сборке,
    // новый APK ставится поверх старого без конфликта.
    signingConfigs {
        create("shock") {
            storeFile = file("shock.keystore")
            storePassword = "shockfiles"
            keyAlias = "shock"
            keyPassword = "shockfiles"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("shock")
        }
        debug {
            signingConfig = signingConfigs.getByName("shock")
        }
    }

    // сборка не должна падать из-за замечаний lint
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    packaging {
        resources {
            excludes += listOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/INDEX.LIST",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/versions/**",
                "META-INF/*.kotlin_module"
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core:1.13.1")                 // FileProvider
    implementation("com.github.mwiede:jsch:0.2.20")              // SFTP
    implementation("commons-net:commons-net:3.9.0")              // FTP
    implementation("com.hierynomus:smbj:0.13.0")                 // SMB2/3
    implementation("com.rapid7.client:dcerpc:0.12.0") {          // список шар сервера (SRVSVC)
        exclude(group = "org.bouncycastle")                      // свой bcprov ниже, иначе дубли классов
        exclude(group = "com.google.guava")                      // старый guava 18 заменён на актуальный ниже
    }
    implementation("com.google.guava:guava:33.0.0-android")
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")     // криптография для smbj
    implementation("com.squareup.okhttp3:okhttp:4.12.0")         // WebDAV (PROPFIND, MKCOL, MOVE)
}
