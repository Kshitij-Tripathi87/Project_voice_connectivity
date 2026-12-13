pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()
    }
}
rootProject.name = "vanessa-android"

include(":core-domain")
include(":policy-engine")
include(":orchestration")
include(":app")
project(":core-domain").projectDir = file("android/core-domain")
project(":policy-engine").projectDir = file("android/policy-engine")
project(":orchestration").projectDir = file("android/orchestration")
project(":app").projectDir = file("android/app")
