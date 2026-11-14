plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    implementation(libs.jackson.databind)
    implementation(libs.jackson.kotlin)
    implementation(libs.jackson.yaml)
    implementation("org.jsoup:jsoup:1.18.1")

    testImplementation(libs.junit.api)
    testImplementation(libs.junit.params)
    testRuntimeOnly(libs.junit.engine)
    testImplementation(libs.assertj)
    testImplementation(libs.mockk)
}
