pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
        maven { url=uri("https://jitpack.io") }
    }
}

rootProject.name = "tachiyomiJ2K"
include(":app")
include(":third_party:flexible-adapter", ":third_party:flexible-adapter-ui")
