import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21
    }
}

dependencyLocking {
    lockAllConfigurations()
}

android {
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }
    namespace = "com.yifeplayte.gboardwetype"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    val gitCommitCount = providers.exec {
        commandLine("git", "rev-list", "--count", "HEAD")
    }.standardOutput.asText.map { it.trim().toIntOrNull() ?: 0 }.getOrElse(0)
    val gitCommitDate = providers.exec {
        commandLine("git", "show", "-s", "--format=%cd", "--date=format:%Y%m%d", "HEAD")
    }.standardOutput.asText.map { it.trim() }.getOrElse("")
    // Keep monotonic above the old epoch-minute scheme while staying reproducible
    // for a given git commit.
    val reproducibleVersionCode = if (gitCommitCount > 0) 30_000_000 + gitCommitCount else 0

    defaultConfig {
        applicationId = "com.yifeplayte.gboardwetype"
        minSdk = 33
        targetSdk = 37
        versionCode = if (reproducibleVersionCode > 0) {
            reproducibleVersionCode
        } else {
            (System.currentTimeMillis() / 60_000L).toInt()
        }
        versionName = if (gitCommitCount > 0) {
            "${gitCommitDate.ifBlank { "dev" }}.$gitCommitCount"
        } else {
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss").format(LocalDateTime.now())
        }
        ndk {
            abiFilters += "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
            }
        }
    }

    signingConfigs {
        create("release") {
            val storePath = System.getenv("SIGNING_STORE_FILE")
            if (!storePath.isNullOrBlank()) {
                storeFile = file(storePath)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isShrinkResources = true
            isMinifyEnabled = true
            proguardFiles("proguard-rules.pro")
            // CI provides SIGNING_STORE_FILE via secrets; local builds without
            // signing env keep the debug fallback so they remain installable.
            signingConfig = if (!System.getenv("SIGNING_STORE_FILE").isNullOrBlank()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    androidResources {
        additionalParameters += "--allow-reserved-package-id"
        additionalParameters += "--package-id"
        additionalParameters += "0x45"
        generateLocaleConfig = true
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging {
        resources.merges += "META-INF/xposed/*"
        jniLibs.useLegacyPackaging = false
    }
}

androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            output.outputFileName.set("GboardWeType-${output.versionName.get()}.apk")
        }
    }
}

tasks.register<Exec>("testNative") {
    group = "verification"
    description = "Run host-side C tests for jinterop helpers"
    commandLine("bash", rootProject.file("scripts/test_native.sh").absolutePath)
}

tasks.named("check") {
    dependsOn("testNative", "lintDebug")
}

dependencies {
    compileOnly(libs.libxposed.api)
    implementation(libs.libxposed.service)
    implementation(libs.ezhooktool.core)
    implementation(libs.ezhooktool.xposed)
    implementation(libs.libsu.core)
    implementation(libs.hiddenapibypass)
    implementation(libs.dexkit)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.material.icons.extended)

    implementation(libs.miuix.ui)
    implementation(libs.miuix.preference)
    implementation(libs.miuix.blur)
    implementation(libs.miuix.icons)
    implementation(libs.miuix.nav)

    testImplementation(libs.junit)
}
