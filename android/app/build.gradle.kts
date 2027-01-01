import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.doc_clemens.ambihue"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.github.doc_clemens.ambihue"
        minSdk = 26
        targetSdk = 34
        versionCode = (System.getenv("VERSION_CODE") ?: "1").toInt()
        versionName = System.getenv("VERSION_NAME") ?: "0.9.0"
    }

    signingConfigs {
        create("release") {
            // 1. CI provides a keystore via env vars; 2. local fork can use keystore.properties; 3. fallback to debug key (unless REQUIRE_RELEASE_SIGNING=true).
            val ksEnv = System.getenv("SIGNING_KEYSTORE")
            val propFile = rootProject.file("keystore.properties")
            val props = Properties().apply {
                if (propFile.exists()) propFile.readText(Charsets.UTF_8).removePrefix("\uFEFF").reader().use(::load)
            }
            val ksProp = props.getProperty("storeFile")?.let { rootProject.file(it) }
            if (ksEnv != null && file(ksEnv).exists()) {
                storeFile = file(ksEnv)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
                storeType = "pkcs12"
            } else if (ksProp != null && ksProp.exists()) {
                storeFile = ksProp
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
                storeType = props.getProperty("storeType", "pkcs12")
            } else if (System.getenv("REQUIRE_RELEASE_SIGNING") == "true") {
                throw GradleException("Release signing keystore is required (SIGNING_KEYSTORE or keystore.properties missing).")
            } else {
                logger.warn("WARNING: Signing release APK with fallback debug keystore (no SIGNING_KEYSTORE or keystore.properties).")
                initWith(getByName("debug"))
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging {
        resources.excludes += setOf(
            "META-INF/versions/*/OSGI-INF/MANIFEST.MF",
            "META-INF/LICENSE.md",
            "META-INF/NOTICE.md",
            "META-INF/*.SF",
            "META-INF/*.DSA",
            "META-INF/*.RSA",
        )
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("com.google.zxing:core:3.6.0")
    implementation("org.bouncycastle:bctls-jdk18on:1.87")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20261213")
}
