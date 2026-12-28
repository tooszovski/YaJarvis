plugins {
    id("com.android.application")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "local.yajarvis.kotlin.app"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    defaultConfig {
        minSdk = 30
        applicationId = "local.yajarvis.kotlin"
        targetSdk = 35
        versionCode = 2
        versionName = "0.2"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    sourceSets["main"].jniLibs.srcDir(rootProject.file("core/target/jni"))
    packaging { jniLibs.keepDebugSymbols += "**/liblocal_command.so" }
    buildTypes {
        create("catalog") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}
dependencies {
    implementation(project(":domain"))
    implementation(project(":audio"))
    implementation(project(":native-integration"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3:1.3.2")
    implementation("androidx.compose.ui:ui:1.7.8")
}
tasks.named("preBuild") { dependsOn(":native-integration:buildNative") }
kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
