plugins {
    kotlin("jvm")
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(project(":core-domain"))
    api(project(":policy-engine"))
    testImplementation(kotlin("test"))
}
