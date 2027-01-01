plugins { id("com.android.library") }
android {
    namespace = "eu.davidea.flexibleadapter"
    compileSdk = AndroidVersions.compileSdk
    defaultConfig { minSdk = AndroidVersions.minSdk }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    api("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.lifecycle:lifecycle-common:2.11.0")
}
