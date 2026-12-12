plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "app.srtstreamer.streaming"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":core:model"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.core.ktx)
    api(project(":core:sync"))
    api(project(":core:settings"))
    api(project(":media:camera"))
    api(project(":media:audio"))
    api(project(":media:encoder"))
    api(project(":media:tsmux"))
    api(project(":transport:srt"))
    api(project(":transport:abr"))
    api(project(":recording"))
    implementation(libs.androidx.lifecycle.service)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
