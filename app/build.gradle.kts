import com.android.build.gradle.internal.api.BaseVariantOutputImpl
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

@Suppress("UNCHECKED_CAST")
val iniConfig = rootProject.extra["stationIni"] as Map<String, Map<String, String>>

fun cfg(section: String, key: String, default: String): String =
    iniConfig[section]?.get(key)?.takeIf { it.isNotBlank() } ?: default

fun quote(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

android {
    namespace = "com.yunzhuo.station"
    compileSdk = 34

    val buildTimestamp = ZonedDateTime.now(ZoneId.of("Asia/Shanghai"))
        .format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))

    defaultConfig {
        applicationId = "com.yunzhuo.station"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0-$buildTimestamp"

        buildConfigField("String", "BUILD_VERSION_TIME", quote(buildTimestamp))
        buildConfigField("String", "DEFAULT_MODEL", quote(cfg("app", "default_model", "d65")))
        buildConfigField("String", "DEFAULT_MODE", quote(cfg("app", "default_mode", "real")))
        buildConfigField("String", "DEFAULT_RTSP_TRANSPORT", quote(cfg("app", "rtsp_transport", "auto")))

        buildConfigField("String", "D75_HOST", quote(cfg("d75", "host", "192.168.8.2")))
        buildConfigField("int", "D75_PORT", cfg("d75", "port", "8001"))
        buildConfigField("String", "D75_RTSP", quote(cfg("d75", "rtsp_url", "rtsp://192.168.8.2:554/H264Stream")))
        buildConfigField("String", "D75_LENS", quote(cfg("d75", "default_lens", "wide")))
        buildConfigField("float", "D75_PITCH", cfg("d75", "default_pitch", "-15.0") + "f")
        buildConfigField("float", "D75_YAW", cfg("d75", "default_yaw", "0.0") + "f")

        buildConfigField("String", "D65_HOST", quote(cfg("d65", "host", "192.168.8.2")))
        buildConfigField("int", "D65_PORT", cfg("d65", "port", "8001"))
        buildConfigField("String", "D65_RTSP", quote(cfg("d65", "rtsp_url", "rtsp://192.168.8.2:554/H264Stream")))
        buildConfigField("String", "D65_LENS", quote(cfg("d65", "default_lens", "wide")))
        buildConfigField("float", "D65_PITCH", cfg("d65", "default_pitch", "-20.0") + "f")
        buildConfigField("float", "D65_YAW", cfg("d65", "default_yaw", "0.0") + "f")

        buildConfigField("String", "JIELIAN_HOST", quote(cfg("jielian", "host", "192.168.8.2")))
        buildConfigField("int", "JIELIAN_PORT", cfg("jielian", "port", "8001"))
        buildConfigField("String", "JIELIAN_RTSP", quote(cfg("jielian", "rtsp_url", "rtsp://192.168.8.2:554/H264Stream")))

        buildConfigField("boolean", "RC_STICK_ENABLED", cfg("rc_stick", "enabled", "true"))
        buildConfigField("int", "RC_STICK_YAW_CHANNEL", cfg("rc_stick", "yaw_channel", "13"))
        buildConfigField("int", "RC_STICK_PITCH_CHANNEL", cfg("rc_stick", "pitch_channel", "14"))
        buildConfigField("boolean", "RC_STICK_INVERT_YAW", cfg("rc_stick", "invert_yaw", "false"))
        buildConfigField("boolean", "RC_STICK_INVERT_PITCH", cfg("rc_stick", "invert_pitch", "false"))
        buildConfigField("int", "RC_STICK_DEADZONE", cfg("rc_stick", "deadzone", "60"))
        buildConfigField("float", "RC_STICK_MAX_SPEED_DPS", cfg("rc_stick", "max_speed_dps", "45.0") + "f")
    }

    buildFeatures {
        buildConfig = true
    }

    applicationVariants.all {
        val variantName = name
        outputs.all {
            (this as BaseVariantOutputImpl).outputFileName =
                "yunzhuo-station-${variantName}-${buildTimestamp}.apk"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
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
}

dependencies {
    implementation(project(":protocol"))
    implementation(files("libs/rcsdk-v1.9.2.aar"))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    testImplementation("junit:junit:4.13.2")
}
