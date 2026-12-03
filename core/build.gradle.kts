plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.okhttp)
    implementation(libs.org.json)

    testImplementation(libs.junit.jupiter)
}

tasks.test {
    useJUnitPlatform()
}
