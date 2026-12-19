plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.kapt")
}

import java.util.Properties

fun String.asBuildConfigString(): String =
    "\"" + replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "") + "\""

val releaseKeystoreProperties = Properties().apply {
    val file = rootProject.file("release-keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

val supabaseUrl = providers.gradleProperty("tickinSupabaseUrl")
    .orElse(providers.environmentVariable("TICKIN_SUPABASE_URL"))
    .getOrElse("")
val supabasePublishableKey = providers.gradleProperty("tickinSupabasePublishableKey")
    .orElse(providers.environmentVariable("TICKIN_SUPABASE_PUBLISHABLE_KEY"))
    .getOrElse("")

android { namespace="com.tickin.host"; compileSdk=35
 defaultConfig {
  applicationId="com.tickin.host"; minSdk=26; targetSdk=35; versionCode=1; versionName="1.0"
  buildConfigField("String", "SUPABASE_URL", supabaseUrl.asBuildConfigString())
  buildConfigField("String", "SUPABASE_PUBLISHABLE_KEY", supabasePublishableKey.asBuildConfigString())
 }
 buildFeatures { compose=true; buildConfig=true }
 signingConfigs {
  create("release") {
   val keystoreFile = releaseKeystoreProperties.getProperty("storeFile")
   if (!keystoreFile.isNullOrBlank()) {
    storeFile = rootProject.file(keystoreFile)
    storePassword = releaseKeystoreProperties.getProperty("storePassword")
    keyAlias = releaseKeystoreProperties.getProperty("hostKeyAlias")
    keyPassword = releaseKeystoreProperties.getProperty("hostKeyPassword")
   }
  }
 }
 buildTypes {
  release {
   isMinifyEnabled = false
   isShrinkResources = false
   signingConfig = signingConfigs.getByName("release")
  }
 }
 compileOptions { sourceCompatibility=JavaVersion.VERSION_17; targetCompatibility=JavaVersion.VERSION_17 }
 kotlinOptions { jvmTarget="17" }
}

val verifySupabaseReleaseConfig = tasks.register("verifySupabaseReleaseConfig") {
    doLast {
        check(supabaseUrl.startsWith("https://") && supabasePublishableKey.isNotBlank()) {
            "Release APK requires TICKIN_SUPABASE_URL and TICKIN_SUPABASE_PUBLISHABLE_KEY " +
                "(or Gradle properties tickinSupabaseUrl and tickinSupabasePublishableKey)."
        }
    }
}
tasks.configureEach {
    if (name == "preReleaseBuild") {
        dependsOn(verifySupabaseReleaseConfig)
    }
}

dependencies {
    implementation(project(":core"))
    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    kapt("androidx.room:room-compiler:2.6.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("org.mindrot:jbcrypt:0.4")
    implementation("com.google.zxing:core:3.5.3")
    implementation("org.bouncycastle:bcprov-jdk18on:1.80")
}
