plugins {
    id("com.android.application") version "9.5.3"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21"
    id("com.google.devtools.ksp") version "2.3.15"
}

val signingVariables = listOf(
    "WEATHER_AUTO_KEYSTORE", "WEATHER_AUTO_STORE_PASSWORD", "WEATHER_AUTO_KEY_ALIAS",
    "WEATHER_AUTO_KEY_PASSWORD",
).associateWith { providers.environmentVariable(it).orNull }
val signRelease = signingVariables.values.all { !it.isNullOrBlank() }
require(signRelease || signingVariables.values.all { it.isNullOrBlank() }) {
    "Provide all four WEATHER_AUTO signing variables or leave all unset."
}

android {
    namespace = "dev.weatherauto.app"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }


    defaultConfig {
        applicationId = "dev.weatherauto.app"
        minSdk = 29
        targetSdk = 36
        versionCode = 2
        versionName = "0.1.1-alpha"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (signRelease) {
            create("distribution") {
                storeFile = file(signingVariables.getValue("WEATHER_AUTO_KEYSTORE")!!)
                storePassword = signingVariables.getValue("WEATHER_AUTO_STORE_PASSWORD")
                keyAlias = signingVariables.getValue("WEATHER_AUTO_KEY_ALIAS")
                keyPassword = signingVariables.getValue("WEATHER_AUTO_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = ".debug"
        }
        release {
            if (signRelease) signingConfig = signingConfigs.getByName("distribution")
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets.getByName("androidTest").assets.directories.add("schemas")

    lint {
        abortOnError = true
    }
}

ksp { arg("room.schemaLocation", "$projectDir/schemas") }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.webkit:webkit:1.18.0")
    implementation("androidx.datastore:datastore-preferences:1.3.0")
    implementation("androidx.room:room-runtime:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.12.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
