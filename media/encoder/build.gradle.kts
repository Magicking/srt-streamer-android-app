plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "app.srtstreamer.media.encoder"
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
    implementation(project(":core:sync"))
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
