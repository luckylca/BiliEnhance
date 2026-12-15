plugins {
    id("com.android.application")
}

repositories {
    google()
    mavenCentral()
    maven("https://api.xposed.info/")
}

android {
    namespace = "io.github.luckylca.bilienhance"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.luckylca.bilienhance"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        buildConfig = true
    }
    sourceSets.getByName("main").assets.srcDir(rootProject.file("third_party"))
}

dependencies {
    compileOnly("de.robv.android.xposed:api:82")
    // This one adapter is loaded with the target class loader and uses Bilibili's RecyclerView.
    compileOnly("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.media3:media3-exoplayer:1.9.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.9.0")
    implementation("androidx.media3:media3-ui:1.9.0")
    implementation("org.jsoup:jsoup:1.23.2")
    implementation("org.libtorrent4j:libtorrent4j:2.1.0-39")
    runtimeOnly("org.libtorrent4j:libtorrent4j-android-arm:2.1.0-39")
    runtimeOnly("org.libtorrent4j:libtorrent4j-android-arm64:2.1.0-39")
    runtimeOnly("org.libtorrent4j:libtorrent4j-android-x86:2.1.0-39")
    runtimeOnly("org.libtorrent4j:libtorrent4j-android-x86_64:2.1.0-39")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test:core:1.5.0")
    androidTestImplementation("junit:junit:4.13.2")
}
