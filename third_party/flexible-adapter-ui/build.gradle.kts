plugins { id("com.android.library") }
android {
    namespace = "eu.davidea.flexibleadapter.helpers"
    compileSdk = AndroidVersions.compileSdk
    defaultConfig { minSdk = AndroidVersions.minSdk }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    api(project(":third_party:flexible-adapter"))
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
}
