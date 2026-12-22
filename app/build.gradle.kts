plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.atlantz.phoneix"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.atlantz.phoneix"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 首版尚无正式签名，先用 debug 签名方便出包测试
            signingConfig = signingConfigs.getByName("debug")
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
        compose = true
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    testOptions {
        unitTests.all { test ->
            // 可选：用本机真实固件跑解析测试，例如 -Pphoneix.testImage=/path/to/fw.img
            val sampleImage = project.findProperty("phoneix.testImage")
            if (sampleImage != null) {
                test.systemProperty("phoneix.testImage", sampleImage.toString())
            }
            // 可选：对着接在电脑上的真实板子跑烧录（RealBoardTest），例如 -Pphoneix.board=/path/to/fw.img -Pphoneix.boardLog=/tmp/log.txt
            for (name in listOf("phoneix.board", "phoneix.boardLog", "phoneix.boardMode", "phoneix.boardPost", "phoneix.proxy")) {
                project.findProperty(name)?.let { test.systemProperty(name, it.toString()) }
            }
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
}
